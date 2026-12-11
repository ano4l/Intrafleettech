package com.intrafleettech.fleet;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intrafleettech.auth.TokenService;
import com.intrafleettech.fleet.FleetController.FleetViews;
import com.intrafleettech.fleet.FleetController.LiveVehicle;
import com.intrafleettech.notify.NotificationController.Notifications;
import com.intrafleettech.tenancy.TenantContext;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The client's vehicles as a stream of Server-Sent Events (progress.md P4-2): first every vehicle, then the ones
 * that changed, at most once per vehicle per interval. An {@code alerts} event says that the client has a new
 * alert; it carries no alert, because who may see which is decided when the user reads them.
 *
 * <p>Each connection holds its request thread (a virtual thread) and reads the same client-scoped view as
 * {@code GET /api/v1/fleet/vehicles}, so a stream can only ever carry its own client's vehicles. The login token
 * travels in the Authorization header; it is checked again while the stream is open, and the stream ends with an
 * {@code expired} event when the token runs out or the user is disabled. The browser then reconnects with a
 * fresh token.
 */
@RestController
public class LiveStreamController {

    public static final String PATH = "/api/v1/stream/positions";

    private static final Logger log = LoggerFactory.getLogger(LiveStreamController.class);

    private final FleetViews views;
    private final Notifications notifications;
    private final ObjectMapper json;
    private final JwtDecoder decoder;
    private final Duration interval;
    private final Duration heartbeat;
    private final Duration recheck;
    private final Duration maxDuration;
    private final Map<Long, Cached> latest = new ConcurrentHashMap<>();
    private volatile boolean stopping;

    private record Cached(long atNanos, List<LiveVehicle> vehicles, long newestAlert) {
    }

    public LiveStreamController(FleetViews views, Notifications notifications, ObjectMapper json, TokenService tokens,
                                @Value("${ift.stream.interval:3s}") Duration interval,
                                @Value("${ift.stream.heartbeat:20s}") Duration heartbeat,
                                @Value("${ift.stream.recheck:30s}") Duration recheck,
                                @Value("${ift.stream.max-duration:1h}") Duration maxDuration) {
        this.views = views;
        this.notifications = notifications;
        this.json = json;
        this.decoder = tokens.decoder();
        this.interval = interval;
        this.heartbeat = heartbeat;
        this.recheck = recheck;
        this.maxDuration = maxDuration;
    }

    @PreDestroy
    void stop() {
        stopping = true;
    }

    @GetMapping(PATH)
    public void stream(HttpServletResponse response) throws IOException {
        long tenant = TenantContext.requireTenantId();
        Jwt token = ((JwtAuthenticationToken) SecurityContextHolder.getContext().getAuthentication()).getToken();

        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("text/event-stream");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no"); // proxies must pass events on as they come
        OutputStream out = response.getOutputStream();

        Map<Long, LiveVehicle> sent = new HashMap<>();
        long started = System.nanoTime();
        long lastWrite = started;
        long lastCheck = started;
        boolean first = true;
        long newestAlert = 0;
        try {
            while (!stopping) {
                long now = System.nanoTime();
                if (now - started >= maxDuration.toNanos()) {
                    write(out, "expired", "{}");
                    return;
                }
                if (now - lastCheck >= recheck.toNanos()) {
                    lastCheck = now;
                    try {
                        decoder.decode(token.getTokenValue());
                    } catch (JwtException e) {
                        write(out, "expired", "{}");
                        return;
                    }
                }
                Cached current = current(tenant);
                List<LiveVehicle> vehicles = current.vehicles();
                if (first) {
                    vehicles.forEach(v -> sent.put(v.id(), v));
                    write(out, "snapshot", json.writeValueAsString(vehicles));
                    newestAlert = current.newestAlert();
                    lastWrite = now;
                    first = false;
                } else {
                    if (current.newestAlert() > newestAlert) {
                        newestAlert = current.newestAlert();
                        write(out, "alerts", "{\"newest\":" + newestAlert + "}");
                        lastWrite = now;
                    }
                    List<LiveVehicle> changed = new ArrayList<>();
                    Map<Long, LiveVehicle> seen = new HashMap<>();
                    for (LiveVehicle vehicle : vehicles) {
                        seen.put(vehicle.id(), vehicle);
                        if (!vehicle.equals(sent.get(vehicle.id()))) {
                            changed.add(vehicle);
                        }
                    }
                    List<Long> removed = sent.keySet().stream().filter(id -> !seen.containsKey(id)).toList();
                    if (!changed.isEmpty()) {
                        write(out, "vehicles", json.writeValueAsString(changed));
                        lastWrite = now;
                    }
                    if (!removed.isEmpty()) {
                        write(out, "removed", json.writeValueAsString(removed));
                        lastWrite = now;
                    }
                    sent.clear();
                    sent.putAll(seen);
                    if (now - lastWrite >= heartbeat.toNanos()) {
                        out.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        lastWrite = now;
                    }
                }
                Thread.sleep(interval);
            }
        } catch (IOException e) {
            log.debug("Live stream closed by the client: {}", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** One read per client per interval, however many of its users are watching. */
    private Cached current(long tenant) {
        long now = System.nanoTime();
        Cached cached = latest.get(tenant);
        if (cached != null && now - cached.atNanos() < interval.toNanos() * 9 / 10) {
            return cached;
        }
        Cached fresh = new Cached(now, views.live(), notifications.newestOfClient());
        latest.put(tenant, fresh);
        return fresh;
    }

    private static void write(OutputStream out, String event, String data) throws IOException {
        out.write(("event: " + event + "\ndata: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
