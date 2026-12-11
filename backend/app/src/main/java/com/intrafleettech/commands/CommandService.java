package com.intrafleettech.commands;

import com.intrafleettech.api.ApiException;
import com.intrafleettech.config.DataSourceConfig.SystemDb;
import com.intrafleettech.config.IftProperties;
import com.intrafleettech.gateway.TraccarClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/**
 * Text commands to trackers and their audit trail in {@code command_log} (progress.md P5-5).
 *
 * <p>A command can only travel down a connection the tracker has opened, and a parked tracker is connected for a
 * few minutes around each report. So a command is queued, sent when the tracker is next connected, and dropped at
 * its expiry time if that never happens. Traccar's own queue is not used: it has no expiry.
 *
 * <p>One command per tracker is in flight at a time. A reply carries no reference to the command it answers, so the
 * newest unanswered command sent to that tracker is the one a reply belongs to.
 */
@Service
public class CommandService {

    private static final Logger log = LoggerFactory.getLogger(CommandService.class);

    private static final int MAX_RESPONSE = 4000;
    /** A reply may still be matched to a command this long after it was sent (after NO_REPLY too). */
    private static final Duration LATE_REPLY = Duration.ofMinutes(10);
    /** Traccar stamps the reply, the database stamps the sending: allow their clocks this much difference. */
    private static final Duration CLOCK_SLACK = Duration.ofSeconds(5);
    /** First key of the advisory lock that serialises sending per tracker. */
    private static final int LOCK_SPACE = 7305;

    private static final String SELECT = """
            SELECT c.id, c.device_id, c.user_id, u.email AS sent_by, c.command, c.status, c.created_at, c.expires_at,
                   c.sent_at, c.response, c.responded_at, c.note
            FROM command_log c LEFT JOIN app_user u ON u.id = c.user_id""";

    private final SystemDb db;
    private final TraccarClient traccar;
    private final IftProperties.Commands settings;
    private final CommandPolicy policy;

    public CommandService(SystemDb db, TraccarClient traccar, IftProperties properties) {
        this.db = db;
        this.traccar = traccar;
        this.settings = properties.commands();
        this.policy = new CommandPolicy(settings.allowed());
    }

    /**
     * @param sentBy e-mail address of the member of staff who queued it
     * @param note   why it has not gone out yet, or why it was cancelled
     */
    public record Command(long id, long deviceId, Long userId, String sentBy, String command, String status,
                          OffsetDateTime createdAt, OffsetDateTime expiresAt, OffsetDateTime sentAt, String response,
                          OffsetDateTime respondedAt, String note) {
    }

    public List<String> allowedWords() {
        return policy.allowed().stream().sorted().toList();
    }

    /**
     * Queues a command for a tracker and tries to send it at once.
     *
     * @param expiry how long it may wait for the tracker to connect; null for the default
     * @throws CommandPolicy.Refused if the command may not be sent
     * @throws ApiException          if the tracker does not exist, is not active, or has too many commands waiting
     */
    public Command queue(long deviceId, long userId, String text, boolean confirmConnectionChange, Duration expiry) {
        String command = policy.check(text, confirmConnectionChange);
        Duration wait = expiry == null ? settings.defaultExpiry() : expiry;
        if (wait.isZero() || wait.isNegative() || wait.compareTo(settings.maxExpiry()) > 0) {
            throw new CommandPolicy.Refused("A command can wait for its tracker for at most "
                    + settings.maxExpiry().toMinutes() + " minutes");
        }
        Long id = db.tx().execute(status -> {
            lock(deviceId);
            Target target = db.jdbc().sql("SELECT tenant_id, status, traccar_device_id FROM device WHERE id = :d")
                    .param("d", deviceId).query(Target.class).optional().orElseThrow(() -> ApiException.notFound("Device"));
            if (!target.sendable()) {
                throw ApiException.conflict("Only an active tracker can be sent commands; activate it first");
            }
            long waiting = db.jdbc().sql("SELECT count(*) FROM command_log WHERE device_id = :d AND status = 'QUEUED'")
                    .param("d", deviceId).query(Long.class).single();
            if (waiting >= settings.maxQueued()) {
                throw ApiException.conflict(waiting + " commands are already waiting for this tracker; cancel some first");
            }
            return db.jdbc().sql("""
                            INSERT INTO command_log (tenant_id, device_id, user_id, command, expires_at)
                            VALUES (:t, :d, :u, :c, now() + make_interval(secs => :wait)) RETURNING id""")
                    .param("t", target.tenantId()).param("d", deviceId).param("u", userId).param("c", command)
                    .param("wait", (double) wait.toSeconds())
                    .query(Long.class).single();
        });
        try {
            dispatch(deviceId);
        } catch (RuntimeException e) {
            log.warn("Command {} queued but the first attempt to send it failed: {}", id, e.getMessage());
        }
        return get(id);
    }

    public Command get(long id) {
        return db.jdbc().sql(SELECT + " WHERE c.id = :id").param("id", id).query(Command.class).optional()
                .orElseThrow(() -> ApiException.notFound("Command"));
    }

    /** A tracker's commands, newest first. */
    public List<Command> list(long deviceId, int limit) {
        return db.jdbc().sql(SELECT + " WHERE c.device_id = :d ORDER BY c.id DESC LIMIT :n")
                .param("d", deviceId).param("n", limit).query(Command.class).list();
    }

    /** Withdraws a command that has not gone out yet. */
    public Command cancel(long deviceId, long commandId, String by) {
        int cancelled = db.jdbc().sql("""
                        UPDATE command_log SET status = 'CANCELLED', note = :note
                        WHERE id = :id AND device_id = :d AND status = 'QUEUED'""")
                .param("note", "Cancelled by " + by).param("id", commandId).param("d", deviceId).update();
        Optional<Command> command = db.jdbc().sql(SELECT + " WHERE c.id = :id AND c.device_id = :d")
                .param("id", commandId).param("d", deviceId).query(Command.class).optional();
        if (command.isEmpty()) {
            throw ApiException.notFound("Command");
        }
        if (cancelled == 0) {
            throw ApiException.conflict("Only a command that is still waiting can be cancelled");
        }
        return command.get();
    }

    /** Sends what is due, for every tracker with a command waiting or in flight. */
    public void dispatchDue() {
        List<Long> devices = db.jdbc().sql("SELECT DISTINCT device_id FROM command_log WHERE status IN ('QUEUED', 'SENT')")
                .query(Long.class).list();
        for (long device : devices) {
            try {
                dispatch(device);
            } catch (RuntimeException e) {
                log.warn("Could not send the commands waiting for tracker {}: {}", device, e.getMessage());
            }
        }
    }

    private record Target(long tenantId, String status, Long traccarDeviceId) {
        boolean sendable() {
            return "ACTIVE".equals(status) && traccarDeviceId != null;
        }
    }

    private record Next(long id, String command) {
    }

    /**
     * Brings one tracker's commands up to date: drops the expired, gives up on a sent one that got no reply, and
     * sends the oldest waiting command if none is in flight and the tracker is connected.
     *
     * <p>The command is marked SENT, and that is committed, before Traccar is called: the tracker's reply can come
     * back through ingest within milliseconds and must find the command it answers. Traccar is never called inside
     * a database transaction.
     */
    public void dispatch(long deviceId) {
        Optional<Target> waiting = db.tx().execute(status -> {
            lock(deviceId);
            db.jdbc().sql("""
                            UPDATE command_log SET status = 'EXPIRED', note = 'The tracker did not connect in time'
                            WHERE device_id = :d AND status = 'QUEUED' AND expires_at <= now()""")
                    .param("d", deviceId).update();
            db.jdbc().sql("""
                            UPDATE command_log SET status = 'NO_REPLY'
                            WHERE device_id = :d AND status = 'SENT' AND sent_at < now() - make_interval(secs => :timeout)""")
                    .param("d", deviceId).param("timeout", (double) settings.replyTimeout().toSeconds()).update();
            boolean idle = db.jdbc().sql("""
                            SELECT EXISTS (SELECT 1 FROM command_log WHERE device_id = :d AND status = 'QUEUED')
                               AND NOT EXISTS (SELECT 1 FROM command_log WHERE device_id = :d AND status = 'SENT')""")
                    .param("d", deviceId).query(Boolean.class).single();
            if (!idle) {
                return Optional.<Target>empty();
            }
            Target target = db.jdbc().sql("SELECT tenant_id, status, traccar_device_id FROM device WHERE id = :d")
                    .param("d", deviceId).query(Target.class).single();
            if (!target.sendable()) {
                db.jdbc().sql("""
                                UPDATE command_log SET status = 'CANCELLED', note = 'The tracker is no longer active'
                                WHERE device_id = :d AND status = 'QUEUED'""")
                        .param("d", deviceId).update();
                return Optional.<Target>empty();
            }
            return Optional.of(target);
        });
        if (waiting == null || waiting.isEmpty()) {
            return;
        }
        long traccarDevice = waiting.get().traccarDeviceId();
        // "offline" is Traccar's word for a closed connection. "unknown" only means no data for a while; the
        // connection may still be open, so that is worth a try.
        try {
            if ("offline".equals(traccar.connectionStatus(traccarDevice))) {
                noteOldest(deviceId, NOT_CONNECTED);
                return;
            }
        } catch (TraccarClient.TraccarException e) {
            noteOldest(deviceId, GATEWAY_DOWN);
            return;
        }
        Optional<Next> next = db.tx().execute(status -> {
            lock(deviceId);
            return db.jdbc().sql("""
                            UPDATE command_log SET status = 'SENT', sent_at = now(), note = NULL
                            WHERE id = (SELECT id FROM command_log
                                        WHERE device_id = :d AND status = 'QUEUED' AND expires_at > now()
                                        ORDER BY id LIMIT 1)
                              AND NOT EXISTS (SELECT 1 FROM command_log WHERE device_id = :d AND status = 'SENT')
                            RETURNING id, command""")
                    .param("d", deviceId).query(Next.class).optional();
        });
        if (next == null || next.isEmpty()) {
            return;
        }
        String problem;
        try {
            if (traccar.sendCommand(traccarDevice, next.get().command()) == TraccarClient.Delivery.SENT) {
                return;
            }
            problem = NOT_CONNECTED;
        } catch (TraccarClient.TraccarException e) {
            log.warn("Command {} could not be handed to the gateway: {}", next.get().id(), e.getMessage());
            problem = GATEWAY_DOWN;
        }
        // It did not go out after all: back in the queue.
        db.jdbc().sql("""
                        UPDATE command_log SET status = 'QUEUED', sent_at = NULL, note = :note
                        WHERE id = :id AND status = 'SENT' AND response IS NULL""")
                .param("note", problem).param("id", next.get().id()).update();
    }

    private static final String NOT_CONNECTED = "The tracker is not connected; the command goes out when it next connects";
    private static final String GATEWAY_DOWN = "The gateway could not be reached; the command stays queued";

    private void noteOldest(long deviceId, String note) {
        db.jdbc().sql("""
                        UPDATE command_log SET note = :note
                        WHERE id = (SELECT id FROM command_log WHERE device_id = :d AND status = 'QUEUED' ORDER BY id LIMIT 1)
                          AND note IS DISTINCT FROM :note""")
                .param("note", note).param("d", deviceId).update();
    }

    private void lock(long deviceId) {
        db.jdbc().sql("SELECT pg_advisory_xact_lock(:space, :device)")
                .param("space", LOCK_SPACE).param("device", (int) deviceId).query((rs, n) -> 0).list();
    }

    /**
     * Stores a tracker's reply against the command it answers: the newest unanswered command sent to that tracker
     * shortly before the reply. Safe to call twice for the same reply (the forwarder delivers it, the tailer reads
     * it again): the second call changes nothing.
     *
     * @param at Traccar's receive time of the reply
     * @return whether a command was waiting for this reply
     */
    public boolean recordReply(String imei, String text, Instant at) {
        String response = text == null ? "" : text.strip();
        if (response.length() > MAX_RESPONSE) {
            response = response.substring(0, MAX_RESPONSE);
        }
        int matched = db.jdbc().sql("""
                        UPDATE command_log SET status = 'ANSWERED', response = :response, responded_at = :at
                        WHERE id = (
                                SELECT c.id FROM command_log c JOIN device d ON d.id = c.device_id
                                WHERE d.imei = :imei AND c.response IS NULL AND c.status IN ('SENT', 'NO_REPLY')
                                  AND c.sent_at <= :at + make_interval(secs => :slack)
                                  AND c.sent_at > :at - make_interval(secs => :late)
                                ORDER BY c.sent_at DESC LIMIT 1)
                          AND NOT EXISTS (
                                SELECT 1 FROM command_log x JOIN device d ON d.id = x.device_id
                                WHERE d.imei = :imei AND x.responded_at = :at)""")
                .param("response", response).param("at", at.atOffset(ZoneOffset.UTC)).param("imei", imei)
                .param("slack", (double) CLOCK_SLACK.toSeconds()).param("late", (double) LATE_REPLY.toSeconds())
                .update();
        if (matched == 0) {
            log.debug("A reply from tracker {} matched no waiting command (already recorded, or not ours)", imei);
        }
        return matched > 0;
    }
}
