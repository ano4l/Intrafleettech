package com.intrafleettech.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intrafleettech.support.IntegrationTest;
import com.intrafleettech.support.TestDatabase;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Throughput of the ingest hot path against a real database, without Traccar or the network in the way: the sink
 * called directly (one record per call, as the forwarder does, and a thousand per call, as the tailer does) and the
 * forward endpoint through the web layer. Every record carries the full pilot reading set (the golden capture).
 *
 * <p>Not part of normal builds. Run:
 * mvn verify -pl app -am -Dgroups=soak -Dift.test.excluded=none -Dtest=IngestBenchmark -Dsurefire.failIfNoSpecifiedTests=false
 */
@Tag("soak")
class IngestBenchmark extends IntegrationTest {

    private static final int DEVICES = 10;

    @Autowired
    private TelemetrySink sink;

    private JsonNode golden;
    private final AtomicInteger second = new AtomicInteger();
    private final Instant base = Instant.now().minus(20, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);

    private String newTracker() throws Exception {
        TenantFixture tenant = newTenant("Bench");
        long vehicle = body(perform(post("/api/v1/vehicles"), tenant.adminToken(), Map.of("regNo", "BN" + unique()))).get("id").asLong();
        String imei = newImei();
        String platform = platformToken();
        long device = body(perform(post("/api/v1/platform/devices"), platform, Map.of("imei", imei, "model", "FMC150"))).get("id").asLong();
        body(perform(post("/api/v1/platform/devices/" + device + "/activate"), platform));
        body(perform(post("/api/v1/platform/devices/" + device + "/assign"), platform,
                Map.of("tenantId", tenant.tenantId(), "vehicleId", vehicle, "effectiveFrom", Instant.now().minus(30, ChronoUnit.DAYS).toString())));
        return imei;
    }

    /** A forward payload as Traccar sends it, for a new second of this tracker's history. */
    private ObjectNode payload(String imei) {
        ObjectNode payload = golden.deepCopy();
        Instant time = base.plusSeconds(second.incrementAndGet());
        ((ObjectNode) payload.get("position")).put("deviceTime", time.toString()).put("fixTime", time.toString())
                .put("serverTime", Instant.now().toString());
        ((ObjectNode) payload.get("device")).put("uniqueId", imei);
        return payload;
    }

    private TelemetryRecord record(String imei) {
        ObjectNode payload = payload(imei);
        return TraccarPositionAdapter.toRecord(imei, payload.get("position"), TelemetryRecord.Source.TRACCAR);
    }

    private static double perSecond(int records, long nanos) {
        return records * 1e9 / nanos;
    }

    private long timeConcurrently(int threads, List<Callable<Void>> work) throws Exception {
        long started = System.nanoTime();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (Future<Void> done : pool.invokeAll(work)) {
                done.get();
            }
        }
        return System.nanoTime() - started;
    }

    @Test
    void throughput() throws Exception {
        try (var in = getClass().getResourceAsStream("/traccar/forward-golden-6.18.1.json")) {
            golden = json.readTree(in);
        }
        List<String> imeis = new ArrayList<>();
        for (int i = 0; i < DEVICES; i++) {
            imeis.add(newTracker());
        }
        // Warm-up: JIT, connection pool, the first chunk.
        for (int i = 0; i < 200; i++) {
            sink.ingest(List.of(record(imeis.get(i % DEVICES))), null, null, null);
        }

        // 1. One record per call, one caller.
        int n = 500;
        long started = System.nanoTime();
        for (int i = 0; i < n; i++) {
            sink.ingest(List.of(record(imeis.get(i % DEVICES))), null, null, null);
        }
        double single = perSecond(n, System.nanoTime() - started);

        // 2. One record per call, six callers (the forward endpoint's concurrency limit).
        n = 3000;
        List<Callable<Void>> calls = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            TelemetryRecord record = record(imeis.get(i % DEVICES));
            calls.add(() -> {
                sink.ingest(List.of(record), null, null, null);
                return null;
            });
        }
        double six = perSecond(n, timeConcurrently(6, calls));

        // 3. A thousand records per call (a tailer page), new rows and then the same rows again (all duplicates).
        n = 5000;
        List<List<TelemetryRecord>> pages = new ArrayList<>();
        for (int page = 0; page < n / 1000; page++) {
            List<TelemetryRecord> records = new ArrayList<>();
            for (int i = 0; i < 1000; i++) {
                records.add(record(imeis.get(i % DEVICES)));
            }
            pages.add(records);
        }
        started = System.nanoTime();
        int inserted = 0;
        for (List<TelemetryRecord> page : pages) {
            inserted += sink.ingest(page, null, null, null).inserted();
        }
        double batchNew = perSecond(n, System.nanoTime() - started);
        assertThat(inserted).isEqualTo(n);
        started = System.nanoTime();
        int duplicates = 0;
        for (List<TelemetryRecord> page : pages) {
            duplicates += sink.ingest(page, null, null, null).duplicates();
        }
        double batchDuplicate = perSecond(n, System.nanoTime() - started);
        assertThat(duplicates).isEqualTo(n);

        // 4. The forward endpoint through the web layer (JSON parsing, the secret, ingest_raw), six callers.
        n = 3000;
        List<Callable<Void>> forwards = new ArrayList<>();
        AtomicInteger refused = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            String body = json.writeValueAsString(payload(imeis.get(i % DEVICES)));
            forwards.add(() -> {
                int status = mvc.perform(post(TraccarForwardController.PATH).contentType(MediaType.APPLICATION_JSON)
                                .header(TraccarForwardController.SECRET_HEADER, TestDatabase.INGEST_SECRET).content(body))
                        .andReturn().getResponse().getStatus();
                if (status != 200) {
                    refused.incrementAndGet();
                }
                return null;
            });
        }
        double forward = perSecond(n, timeConcurrently(6, forwards));

        System.out.printf("Benchmark (records/s): sink 1 per call, 1 caller %.0f | 1 per call, 6 callers %.0f | "
                        + "1000 per call new %.0f | 1000 per call duplicates %.0f | forward endpoint, 6 callers %.0f (refused %d)%n",
                single, six, batchNew, batchDuplicate, forward, refused.get());
    }
}
