package com.intrafleettech.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.intrafleettech.config.IftProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Traccar's REST API, used only to register and disable trackers (progress.md P2-3). Traccar is a gateway here:
 * the device list in our registry is the truth and Traccar is kept in step with it.
 *
 * <p>Devices are registered with no model on purpose. Traccar converts several Teltonika readings only when it
 * knows the model, and maps different readings to the same name (12, 83 and 107 all become "fuelUsed"). Without a
 * model those readings arrive raw as "io&lt;id&gt;" and our own AVL dictionary converts them.
 */
@Component
public class TraccarClient {

    private static final Logger log = LoggerFactory.getLogger(TraccarClient.class);

    private final IftProperties.Traccar settings;
    private final RestClient anonymous;
    private final RestClient client;

    public TraccarClient(IftProperties properties, RestClient.Builder builder) {
        this.settings = properties.traccar();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.anonymous = builder.clone().baseUrl(settings.apiUrl()).requestFactory(factory).build();
        this.client = builder.clone().baseUrl(settings.apiUrl()).requestFactory(factory)
                .defaultHeaders(headers -> {
                    if (settings.apiEmail() != null && !settings.apiEmail().isBlank()) {
                        headers.setBasicAuth(settings.apiEmail(), settings.apiPassword());
                    }
                })
                .build();
    }

    public record TraccarDevice(long id, String uniqueId, String name, boolean disabled) {
    }

    /**
     * Makes sure the configured gateway account works and is a Traccar administrator. On a fresh Traccar with no
     * users, creates it (Traccar makes the first registered user an administrator) and then closes Traccar's open
     * registration.
     */
    public void ensureAdminAccount() {
        if (settings.apiEmail() == null || settings.apiEmail().isBlank()
                || settings.apiPassword() == null || settings.apiPassword().isBlank()) {
            throw new TraccarException("TRACCAR_ADMIN_EMAIL and TRACCAR_ADMIN_PASSWORD are not set", null);
        }
        boolean created = false;
        try {
            client.get().uri("/api/devices?uniqueId=000000000000000").retrieve().toBodilessEntity();
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() != 401) {
                throw new TraccarException("Traccar check failed: HTTP " + e.getStatusCode().value(), e);
            }
            log.info("Traccar rejected the gateway account; trying to create it as the first Traccar user");
            try {
                anonymous.post().uri("/api/users").contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("name", "Intrafleettech gateway", "email", settings.apiEmail(),
                                "password", settings.apiPassword()))
                        .retrieve().toBodilessEntity();
                created = true;
            } catch (RestClientException failed) {
                throw new TraccarException("Could not create the Traccar gateway account (does Traccar already have "
                        + "users, or the account another password?); create it by hand as an administrator", failed);
            }
        } catch (RestClientException e) {
            throw new TraccarException("Traccar unreachable at " + settings.apiUrl(), e);
        }
        // An ordinary Traccar user sees only its own devices: the sync would then miss the rest without any error.
        if (!isAdministrator()) {
            throw new TraccarException("The Traccar account " + settings.apiEmail() + " is not an administrator; "
                    + "make it one in Traccar (Settings, Users)", null);
        }
        if (created) {
            closeRegistration();
        }
    }

    /** An administrator sees every user, itself included, marked as administrator. */
    private boolean isAdministrator() {
        JsonNode users = call(() -> client.get().uri("/api/users").retrieve().body(JsonNode.class));
        if (users != null && users.isArray()) {
            for (JsonNode user : users) {
                if (settings.apiEmail().equalsIgnoreCase(user.path("email").asText()) && user.path("administrator").asBoolean(false)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Nobody else should be able to make themselves a Traccar account once ours exists. Not fatal if it fails. */
    private void closeRegistration() {
        try {
            JsonNode server = client.get().uri("/api/server").retrieve().body(JsonNode.class);
            if (server instanceof com.fasterxml.jackson.databind.node.ObjectNode settingsNode && server.path("registration").asBoolean(false)) {
                settingsNode.put("registration", false);
                client.put().uri("/api/server").contentType(MediaType.APPLICATION_JSON).body(settingsNode)
                        .retrieve().toBodilessEntity();
                log.info("Closed Traccar's open user registration");
            }
        } catch (RestClientException e) {
            log.warn("Could not close Traccar's open user registration; do it in Traccar (Settings, Server): {}", e.getMessage());
        }
    }

    private volatile boolean accountChecked;

    private void checkAccountOnce() {
        if (!accountChecked) {
            ensureAdminAccount();
            accountChecked = true;
        }
    }

    /**
     * The device with this identifier, if Traccar has it. Asks by identifier first and, if that finds nothing, looks
     * through the full list: the filtered query can leave out a device another Traccar user created.
     */
    public Optional<TraccarDevice> findByUniqueId(String uniqueId) {
        checkAccountOnce();
        JsonNode list = call(() -> client.get().uri("/api/devices?uniqueId={u}", uniqueId).retrieve().body(JsonNode.class));
        if (list != null && list.isArray() && !list.isEmpty()) {
            return Optional.of(toDevice(list.get(0)));
        }
        return listDevices().stream().filter(device -> uniqueId.equals(device.uniqueId())).findFirst();
    }

    /** Every device Traccar knows about (the admin account sees all of them). */
    public java.util.List<TraccarDevice> listDevices() {
        checkAccountOnce();
        JsonNode list = call(() -> client.get().uri("/api/devices?all=true").retrieve().body(JsonNode.class));
        java.util.List<TraccarDevice> devices = new java.util.ArrayList<>();
        if (list != null && list.isArray()) {
            list.forEach(node -> devices.add(toDevice(node)));
        }
        return devices;
    }

    /** Registers the tracker in Traccar (or re-enables it) and returns Traccar's device id. */
    public long ensureRegistered(String imei, String name) {
        return ensureRegistered(imei, name, findByUniqueId(imei));
    }

    /** As {@link #ensureRegistered(String, String)}, for a caller that already knows what Traccar has. */
    public long ensureRegistered(String imei, String name, Optional<TraccarDevice> existing) {
        if (existing.isPresent()) {
            TraccarDevice device = existing.get();
            if (device.disabled() || !name.equals(device.name())) {
                update(device.id(), imei, name, false);
            }
            return device.id();
        }
        checkAccountOnce();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("uniqueId", imei);
        JsonNode created = call(() -> client.post().uri("/api/devices").contentType(MediaType.APPLICATION_JSON)
                .body(body).retrieve().body(JsonNode.class));
        return created.path("id").asLong();
    }

    /** Disables the tracker in Traccar so its connections are refused. A device Traccar does not have needs nothing. */
    public void disable(String imei) {
        findByUniqueId(imei).ifPresent(this::disable);
    }

    public void disable(TraccarDevice device) {
        if (!device.disabled()) {
            update(device.id(), device.uniqueId(), device.name(), true);
        }
    }

    /** What became of a command handed to Traccar. */
    public enum Delivery {
        /** Written to the tracker's open connection. */
        SENT,
        /** The tracker has no open connection; nothing was sent or kept. */
        NOT_CONNECTED
    }

    /**
     * Sends a text command down the tracker's open connection (Codec 12). Traccar is told not to keep the command
     * when the tracker is not connected ("noQueue"): its own queue has no expiry, ours does.
     *
     * @throws TraccarException if Traccar cannot be reached or refuses for another reason
     */
    public Delivery sendCommand(long traccarDeviceId, String text) {
        checkAccountOnce();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("deviceId", traccarDeviceId);
        body.put("type", "custom");
        body.put("attributes", Map.of("data", text, "noQueue", true));
        try {
            HttpStatusCode status = client.post().uri("/api/commands/send").contentType(MediaType.APPLICATION_JSON)
                    .body(body).retrieve().toBodilessEntity().getStatusCode();
            if (status.value() == 202) {
                // Traccar says it queued the command, which "noQueue" should have prevented.
                log.warn("Traccar queued a command for device {} instead of refusing it; it has no expiry there", traccarDeviceId);
            }
            return Delivery.SENT;
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 401) {
                accountChecked = false;
            }
            String reply = e.getResponseBodyAsString();
            if (reply != null && reply.contains("Failed to send command")) {
                return Delivery.NOT_CONNECTED;
            }
            throw new TraccarException("Traccar refused the command: HTTP " + e.getStatusCode().value(), e);
        } catch (RestClientException e) {
            throw new TraccarException("Traccar unreachable at " + settings.apiUrl(), e);
        }
    }

    /** Traccar's view of the tracker's connection: "online", "offline" or "unknown". */
    public String connectionStatus(long traccarDeviceId) {
        checkAccountOnce();
        JsonNode list = call(() -> client.get().uri("/api/devices?id={id}", traccarDeviceId).retrieve().body(JsonNode.class));
        if (list != null && list.isArray() && !list.isEmpty()) {
            return list.get(0).path("status").asText("unknown");
        }
        return "unknown";
    }

    private void update(long id, String imei, String name, boolean disabled) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("name", name);
        body.put("uniqueId", imei);
        body.put("disabled", disabled);
        call(() -> client.put().uri("/api/devices/{id}", id).contentType(MediaType.APPLICATION_JSON)
                .body(body).retrieve().toBodilessEntity());
    }

    private static TraccarDevice toDevice(JsonNode node) {
        return new TraccarDevice(node.path("id").asLong(), node.path("uniqueId").asText(),
                node.path("name").asText(), node.path("disabled").asBoolean(false));
    }

    private <T> T call(java.util.function.Supplier<T> request) {
        try {
            return request.get();
        } catch (RestClientResponseException e) {
            HttpStatusCode status = e.getStatusCode();
            if (status.value() == 401) {
                accountChecked = false; // Traccar's database was replaced: set the account up again on the next call
            }
            throw new TraccarException("Traccar request failed: HTTP " + status.value(), e);
        } catch (RestClientException e) {
            throw new TraccarException("Traccar unreachable at " + settings.apiUrl(), e);
        }
    }

    public static class TraccarException extends RuntimeException {
        public TraccarException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
