package com.intrafleettech.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intrafleettech.config.IftProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Feeder A (progress.md P2-6): Traccar posts every decoded position here (forward.type = json).
 *
 * <p>Answers 2xx only after the record is committed, or quarantined; any database failure gives 5xx so Traccar
 * retries. Bad data is never answered with 4xx, because Traccar would retry it forever: it is quarantined instead.
 * Must be kept off the public proxy, and every call must carry the shared secret, which is checked before the body
 * is read. A body larger than {@link #MAX_BODY_BYTES} is refused unread: a position is a few kilobytes.
 *
 * <p>Traccar sends one HTTP call per position. When many trackers flush a backlog at once that is thousands of calls
 * in a burst; only {@code ift.ingest.forward-concurrency} are written at a time and the rest get 503 at once, which
 * Traccar retries with backoff (and the tailer recovers anything it gives up on). Without this limit the burst
 * queues on the system connection pool and starves logins, platform staff and the tailer.
 */
@RestController
public class TraccarForwardController {

    public static final String PATH = "/internal/ingest/traccar/positions";
    public static final String SECRET_HEADER = "X-Ingest-Secret";
    public static final int MAX_BODY_BYTES = 64 * 1024;

    private static final Logger log = LoggerFactory.getLogger(TraccarForwardController.class);

    private final TelemetrySink sink;
    private final com.intrafleettech.commands.CommandService commands;
    private final ObjectMapper json;
    private final byte[] secret;
    private final Semaphore writers;
    private final io.micrometer.core.instrument.Counter throttled;

    public TraccarForwardController(TelemetrySink sink, com.intrafleettech.commands.CommandService commands,
                                    ObjectMapper json, IftProperties properties,
                                    io.micrometer.core.instrument.MeterRegistry meters) {
        this.sink = sink;
        this.commands = commands;
        this.json = json;
        this.writers = new Semaphore(Math.max(1, properties.ingest().forwardConcurrency()));
        this.throttled = meters.counter("ift.ingest.forward.throttled");
        String configured = properties.ingest().sharedSecret();
        this.secret = configured == null || configured.length() < 32 || IftProperties.isPlaceholder(configured)
                ? null : configured.getBytes(StandardCharsets.UTF_8);
        if (secret == null) {
            log.warn("IFT_INGEST_SECRET is missing, shorter than 32 characters or still the .env.example placeholder: "
                    + "the Traccar forward endpoint refuses all calls");
        }
    }

    @PostMapping(PATH)
    public ResponseEntity<TelemetrySink.Result> receive(
            @RequestHeader(name = SECRET_HEADER, required = false) String presented,
            HttpServletRequest request) {
        if (secret == null) {
            return ResponseEntity.status(503).build();
        }
        if (presented == null || !MessageDigest.isEqual(secret, presented.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(401).build();
        }
        // Read before taking a writer permit, so a slow sender does not hold one.
        String body;
        try {
            if (request.getContentLengthLong() > MAX_BODY_BYTES) {
                return ResponseEntity.status(413).build();
            }
            byte[] bytes = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                return ResponseEntity.status(413).build();
            }
            body = new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return ResponseEntity.status(503).build(); // the connection broke: Traccar sends it again
        }
        try {
            if (!writers.tryAcquire(200, TimeUnit.MILLISECONDS)) { // reject fast: a held request still holds a connection
                throttled.increment();
                return ResponseEntity.status(503).header("Retry-After", "1").build();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ResponseEntity.status(503).build();
        }
        try {
            return store(body);
        } finally {
            writers.release();
        }
    }

    private ResponseEntity<TelemetrySink.Result> store(String body) {
        JsonNode payload;
        try {
            payload = json.readTree(body);
        } catch (Exception e) {
            sink.quarantineMalformed(TelemetryRecord.Source.TRACCAR.name(), null,
                    json.createObjectNode().put("body", body), "MALFORMED");
            return ResponseEntity.ok(new TelemetrySink.Result(0, 0, 1, List.of()));
        }
        JsonNode position = payload.path("position");
        String imei = payload.path("device").path("uniqueId").asText(null);
        TelemetryRecord record;
        try {
            if (position.isMissingNode() || imei == null) {
                throw new IllegalArgumentException("payload has no position or device.uniqueId");
            }
            java.util.Optional<String> reply = TraccarPositionAdapter.commandReply(position);
            if (reply.isPresent()) {
                // A tracker's answer to a command, not a position (a database failure here gives 5xx: Traccar retries).
                commands.recordReply(imei, reply.get(), TraccarPositionAdapter.parseTime(position.path("serverTime")));
                return ResponseEntity.ok(new TelemetrySink.Result(0, 0, 0, List.of()));
            }
            record = TraccarPositionAdapter.toRecord(imei, position, TelemetryRecord.Source.TRACCAR);
        } catch (RuntimeException e) {
            log.info("Quarantining a Traccar payload that could not be read: {}", e.getMessage());
            sink.quarantineMalformed(TelemetryRecord.Source.TRACCAR.name(), imei, payload, "MALFORMED");
            return ResponseEntity.ok(new TelemetrySink.Result(0, 0, 1, List.of()));
        }
        TelemetrySink.Result result = sink.ingest(List.of(record), imei, payload, TelemetryRecord.Source.TRACCAR.name());
        return ResponseEntity.ok(new TelemetrySink.Result(result.inserted(), result.duplicates(), result.quarantined(), List.of()));
    }
}
