package com.intrafleettech.notify;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.intrafleettech.api.ApiException;
import com.intrafleettech.auth.CurrentUser;
import com.intrafleettech.auth.Role;
import com.intrafleettech.config.DataSourceConfig.TenantDb;
import com.intrafleettech.tenancy.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

/**
 * The signed-in user's alerts and the client's alert rules (progress.md Phase 8, item 4).
 *
 * <p>An alert is seen by the users its rules name: everyone, administrators and dispatchers, administrators
 * only, or the one user who made a personal rule. Who may change what:
 * <ul>
 *   <li>shared rules (any audience but "only me"): administrators and dispatchers;</li>
 *   <li>a personal rule: any user, for themselves; nobody else sees or changes it.</li>
 * </ul>
 * Reading is per user: each has their own "seen up to here" mark.
 */
@RestController
@RequestMapping("/api/v1/alerts")
public class NotificationController {

    public static final Set<String> AUDIENCES = Set.of("EVERYONE", "DISPATCH", "ADMINS", "ME");
    static final int MAX_RULES = 300;
    /** The bell shows "99+" beyond this; nobody needs the exact number. */
    static final int UNREAD_CAP = 100;

    /**
     * @param data   what the alert says, as it was when it happened: vehicle, site, driver, speeds (by kind)
     * @param unread newer than the user's "seen up to here" mark
     */
    public record Alert(long id, String kind, Long vehicleId, Long geofenceId, OffsetDateTime occurredAt,
                        OffsetDateTime createdAt, @JsonRawValue String data, boolean unread) {
    }

    /** @param more there are older alerts than these */
    public record Alerts(List<Alert> items, int unread, boolean more) {
    }

    /** @param latestId the newest alert this user can see; 0 if none. Pass it back to mark everything seen. */
    public record Unread(int count, long latestId) {
    }

    public record SeenRequest(@NotNull Long upTo) {
    }

    /**
     * @param siteRemoved the rule's site has been removed, so the rule can no longer match
     * @param mine        a personal rule of the caller
     */
    public record Rule(long id, String kind, Long geofenceId, String geofenceName, boolean siteRemoved, Long vehicleId,
                       String regNo, String audience, boolean enabled, boolean mine, OffsetDateTime activeFrom) {
    }

    public record RuleRequest(@NotBlank String kind, Long geofenceId, Long vehicleId, @NotBlank String audience) {
    }

    /** Either field may be left out. Switching a rule on again makes it count from that moment. */
    public record RuleChange(String audience, Boolean enabled) {
    }

    private final Notifications notifications;

    public NotificationController(Notifications notifications) {
        this.notifications = notifications;
    }

    /** The user's alerts, newest first. {@code before} continues an earlier page from its last id. */
    @GetMapping
    public Alerts list(@RequestParam(required = false) Long before, @RequestParam(defaultValue = "50") int limit) {
        return notifications.list(before, Math.max(1, Math.min(limit, 200)));
    }

    @GetMapping("/unread")
    public Unread unread() {
        return notifications.unread();
    }

    /** Marks every alert up to {@code upTo} as seen by this user. The mark never moves back. */
    @PostMapping("/seen")
    public Unread seen(@Valid @RequestBody SeenRequest request) {
        return notifications.seen(request.upTo());
    }

    @GetMapping("/rules")
    public List<Rule> rules() {
        return notifications.rules();
    }

    @PostMapping("/rules")
    @ResponseStatus(HttpStatus.CREATED)
    public Rule create(@Valid @RequestBody RuleRequest request) {
        return notifications.create(request);
    }

    @PutMapping("/rules/{id}")
    public Rule change(@PathVariable long id, @RequestBody RuleChange change) {
        return notifications.change(id, change);
    }

    @DeleteMapping("/rules/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable long id) {
        notifications.delete(id);
    }

    @Service
    @Transactional
    public static class Notifications {

        /** Which alerts the user (:user, :role) may see. */
        private static final String VISIBLE = """
                (n.audience = 'EVERYONE'
                 OR (n.audience = 'DISPATCH' AND :role IN ('TENANT_ADMIN', 'DISPATCHER'))
                 OR (n.audience = 'ADMINS' AND :role = 'TENANT_ADMIN')
                 OR :user = ANY (n.user_ids))""";
        /** Newer than the user's mark, and not from before the user existed. */
        private static final String UNREAD = """
                (n.id > COALESCE((SELECT s.seen_up_to FROM notification_seen s WHERE s.user_id = :user), 0)
                 AND n.created_at >= (SELECT u.created_at FROM app_user u WHERE u.id = :user))""";

        private static final String RULES = """
                SELECT r.id, r.kind, r.geofence_id, g.name AS geofence_name, g.active_until IS NOT NULL AS site_removed,
                       r.vehicle_id, v.reg_no, r.audience, r.enabled, r.audience = 'ME' AS mine, r.active_from
                FROM notify_rule r
                LEFT JOIN geofence g ON g.id = r.geofence_id
                LEFT JOIN vehicle v ON v.id = r.vehicle_id
                WHERE r.tenant_id = :t AND (r.audience <> 'ME' OR r.created_by = :user)""";

        private final TenantDb db;

        public Notifications(TenantDb db) {
            this.db = db;
        }

        @Transactional(readOnly = true)
        public Alerts list(Long before, int limit) {
            CurrentUser user = CurrentUser.get();
            List<Alert> items = db.jdbc().sql("SELECT n.id, n.kind, n.vehicle_id, n.geofence_id, n.occurred_at, n.created_at, "
                            + "n.data::text AS data, " + UNREAD + " AS unread FROM notification n "
                            + "WHERE n.tenant_id = :t AND (CAST(:before AS bigint) IS NULL OR n.id < :before) AND " + VISIBLE
                            + " ORDER BY n.id DESC LIMIT :limit")
                    .param("t", TenantContext.requireTenantId()).param("before", before).param("limit", limit + 1)
                    .param("user", user.userId()).param("role", user.role().name())
                    .query((rs, n) -> new Alert(rs.getLong("id"), rs.getString("kind"), (Long) rs.getObject("vehicle_id"),
                            (Long) rs.getObject("geofence_id"), rs.getObject("occurred_at", OffsetDateTime.class),
                            rs.getObject("created_at", OffsetDateTime.class), rs.getString("data"), rs.getBoolean("unread")))
                    .list();
            boolean more = items.size() > limit;
            return new Alerts(more ? items.subList(0, limit) : items, unread().count(), more);
        }

        @Transactional(readOnly = true)
        public Unread unread() {
            CurrentUser user = CurrentUser.get();
            long tenant = TenantContext.requireTenantId();
            int count = db.jdbc().sql("SELECT count(*) FROM (SELECT 1 FROM notification n WHERE n.tenant_id = :t AND "
                            + VISIBLE + " AND " + UNREAD + " LIMIT :cap) x")
                    .param("t", tenant).param("user", user.userId()).param("role", user.role().name())
                    .param("cap", UNREAD_CAP).query(Integer.class).single();
            long latest = db.jdbc().sql("SELECT COALESCE(max(n.id), 0) FROM notification n WHERE n.tenant_id = :t AND " + VISIBLE)
                    .param("t", tenant).param("user", user.userId()).param("role", user.role().name())
                    .query(Long.class).single();
            return new Unread(count, latest);
        }

        public Unread seen(long upTo) {
            CurrentUser user = CurrentUser.get();
            long tenant = TenantContext.requireTenantId();
            // Never beyond what exists: an alert made a moment later must still show as new.
            db.jdbc().sql("""
                            INSERT INTO notification_seen (user_id, tenant_id, seen_up_to)
                            VALUES (:user, :t, LEAST(:upTo, COALESCE((SELECT max(id) FROM notification WHERE tenant_id = :t), 0)))
                            ON CONFLICT (user_id) DO UPDATE SET
                                seen_up_to = GREATEST(notification_seen.seen_up_to, EXCLUDED.seen_up_to), updated_at = now()""")
                    .param("user", user.userId()).param("t", tenant).param("upTo", Math.max(0, upTo)).update();
            return unread();
        }

        /** The newest alert of the client, whoever may see it: the live stream's "something new" signal. */
        @Transactional(readOnly = true)
        public long newestOfClient() {
            return db.jdbc().sql("SELECT COALESCE(max(id), 0) FROM notification WHERE tenant_id = :t")
                    .param("t", TenantContext.requireTenantId()).query(Long.class).single();
        }

        // ------------------------------------------------------------------------------------------- rules

        @Transactional(readOnly = true)
        public List<Rule> rules() {
            return db.jdbc().sql(RULES + " ORDER BY r.audience = 'ME', r.kind, g.name NULLS FIRST, v.reg_no NULLS FIRST, r.id")
                    .param("t", TenantContext.requireTenantId()).param("user", CurrentUser.get().userId())
                    .query(Notifications::rule).list();
        }

        private Rule get(long id) {
            return db.jdbc().sql(RULES + " AND r.id = :id")
                    .param("t", TenantContext.requireTenantId()).param("user", CurrentUser.get().userId()).param("id", id)
                    .query(Notifications::rule).optional().orElseThrow(() -> ApiException.notFound("Alert rule"));
        }

        public Rule create(RuleRequest request) {
            long tenant = TenantContext.requireTenantId();
            CurrentUser user = CurrentUser.get();
            if (!NotificationDispatcher.KINDS.contains(request.kind())) {
                throw ApiException.badRequest("Unknown kind of alert");
            }
            String audience = audience(request.audience(), user);
            boolean site = NotificationDispatcher.SITE_KINDS.contains(request.kind());
            if (request.geofenceId() != null) {
                if (!site) {
                    throw ApiException.badRequest("Only arrival and departure alerts can name a site");
                }
                db.jdbc().sql("SELECT id FROM geofence WHERE tenant_id = :t AND id = :id AND active_until IS NULL")
                        .param("t", tenant).param("id", request.geofenceId()).query(Long.class).optional()
                        .orElseThrow(() -> ApiException.notFound("Site"));
            }
            if (request.vehicleId() != null) {
                db.jdbc().sql("SELECT id FROM vehicle WHERE tenant_id = :t AND id = :id")
                        .param("t", tenant).param("id", request.vehicleId()).query(Long.class).optional()
                        .orElseThrow(() -> ApiException.notFound("Vehicle"));
            }
            long existing = db.jdbc().sql("SELECT count(*) FROM notify_rule WHERE tenant_id = :t")
                    .param("t", tenant).query(Long.class).single();
            if (existing >= MAX_RULES) {
                throw ApiException.conflict("A client can have at most " + MAX_RULES + " alert rules");
            }
            try {
                long id = db.jdbc().sql("""
                                INSERT INTO notify_rule (tenant_id, kind, geofence_id, vehicle_id, audience, created_by)
                                VALUES (:t, :kind, :site, :vehicle, :audience, :user) RETURNING id""")
                        .param("t", tenant).param("kind", request.kind()).param("site", request.geofenceId())
                        .param("vehicle", request.vehicleId()).param("audience", audience).param("user", user.userId())
                        .query(Long.class).single();
                return get(id);
            } catch (DuplicateKeyException e) {
                throw ApiException.conflict("This alert is already set up");
            }
        }

        public Rule change(long id, RuleChange change) {
            CurrentUser user = CurrentUser.get();
            Rule before = locked(id, user);
            String audience = change.audience() == null ? before.audience() : audience(change.audience(), user);
            boolean enabled = change.enabled() == null ? before.enabled() : change.enabled();
            try {
                // A personal rule belongs to whoever made it personal; a rule switched on again counts from now.
                db.jdbc().sql("""
                                UPDATE notify_rule SET audience = :audience, enabled = :enabled,
                                    created_by = CASE WHEN :audience = 'ME' THEN :user ELSE created_by END,
                                    active_from = CASE WHEN :enabled AND NOT enabled THEN now() ELSE active_from END,
                                    updated_at = now()
                                WHERE tenant_id = :t AND id = :id""")
                        .param("audience", audience).param("enabled", enabled).param("user", user.userId())
                        .param("t", TenantContext.requireTenantId()).param("id", id).update();
            } catch (DuplicateKeyException e) {
                throw ApiException.conflict("This alert is already set up");
            }
            return get(id);
        }

        public void delete(long id) {
            locked(id, CurrentUser.get());
            db.jdbc().sql("DELETE FROM notify_rule WHERE tenant_id = :t AND id = :id")
                    .param("t", TenantContext.requireTenantId()).param("id", id).update();
        }

        /** The rule, locked, if the user may change it. Another user's personal rule does not exist for them. */
        private Rule locked(long id, CurrentUser user) {
            db.jdbc().sql("""
                            SELECT id FROM notify_rule
                            WHERE tenant_id = :t AND id = :id AND (audience <> 'ME' OR created_by = :user) FOR UPDATE""")
                    .param("t", TenantContext.requireTenantId()).param("id", id).param("user", user.userId())
                    .query(Long.class).optional().orElseThrow(() -> ApiException.notFound("Alert rule"));
            Rule rule = get(id);
            if (!rule.mine() && !managesSharedRules(user)) {
                throw new ApiException(HttpStatus.FORBIDDEN, "Only administrators and dispatchers change shared alerts");
            }
            return rule;
        }

        private static String audience(String requested, CurrentUser user) {
            if (!AUDIENCES.contains(requested)) {
                throw ApiException.badRequest("Unknown audience");
            }
            if (!"ME".equals(requested) && !managesSharedRules(user)) {
                throw new ApiException(HttpStatus.FORBIDDEN, "Only administrators and dispatchers set up alerts for others");
            }
            return requested;
        }

        private static boolean managesSharedRules(CurrentUser user) {
            return user.role() == Role.TENANT_ADMIN || user.role() == Role.DISPATCHER;
        }

        private static Rule rule(ResultSet rs, int row) throws SQLException {
            return new Rule(rs.getLong("id"), rs.getString("kind"), (Long) rs.getObject("geofence_id"),
                    rs.getString("geofence_name"), rs.getBoolean("site_removed"), (Long) rs.getObject("vehicle_id"),
                    rs.getString("reg_no"), rs.getString("audience"), rs.getBoolean("enabled"), rs.getBoolean("mine"),
                    rs.getObject("active_from", OffsetDateTime.class));
        }
    }
}
