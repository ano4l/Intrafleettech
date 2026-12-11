package com.intrafleettech.platform;

import com.intrafleettech.api.ApiException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intrafleettech.config.DataSourceConfig.SystemDb;
import com.intrafleettech.processing.DeviceProcessor;
import com.intrafleettech.processing.ProcessingScheduler;
import com.intrafleettech.processing.TenantSettings;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.List;

/** Intrafleettech staff: create and manage clients (tenants) and their first users. System datasource. */
@RestController
@RequestMapping("/api/v1/platform/tenants")
@PreAuthorize("hasRole('PLATFORM_ADMIN')")
public class PlatformTenantController {

    private final SystemDb db;
    private final PasswordEncoder passwords;
    private final ObjectMapper json;
    private final DeviceProcessor processor;
    private final ApplicationEventPublisher events;

    public PlatformTenantController(SystemDb db, PasswordEncoder passwords, ObjectMapper json,
                                    DeviceProcessor processor, ApplicationEventPublisher events) {
        this.db = db;
        this.passwords = passwords;
        this.json = json;
        this.processor = processor;
        this.events = events;
    }

    public record Tenant(long id, String name, String status, boolean internal, OffsetDateTime createdAt) {
    }

    public record TenantRequest(@NotBlank @Size(max = 120) String name,
                                @Pattern(regexp = "ACTIVE|SUSPENDED") String status) {
    }

    public record TenantUserRequest(
            @NotBlank @Email @Size(max = 200) String email,
            @NotBlank @Size(max = 100) String displayName,
            @NotBlank @Size(min = 12, max = 200) String password,
            @NotNull @Pattern(regexp = "TENANT_ADMIN|DISPATCHER|VIEWER") String role
    ) {
    }

    public record CreatedUser(long id, long tenantId, String email, String role) {
    }

    private static final String COLUMNS = "id, name, status, internal, created_at";

    @GetMapping
    public List<Tenant> list() {
        return db.jdbc().sql("SELECT " + COLUMNS + " FROM tenant ORDER BY name").query(Tenant.class).list();
    }

    @GetMapping("/{id}")
    public Tenant get(@PathVariable long id) {
        return db.jdbc().sql("SELECT " + COLUMNS + " FROM tenant WHERE id = :id").param("id", id)
                .query(Tenant.class).optional().orElseThrow(() -> ApiException.notFound("Tenant"));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Tenant create(@Valid @RequestBody TenantRequest request) {
        long id = db.jdbc().sql("INSERT INTO tenant (name, status) VALUES (:name, :status) RETURNING id")
                .param("name", request.name().trim())
                .param("status", request.status() == null ? "ACTIVE" : request.status())
                .query(Long.class).single();
        // The alerts nobody should have to ask for (the same three V9 gave the clients that existed then).
        db.jdbc().sql("""
                        INSERT INTO notify_rule (tenant_id, kind, audience)
                        VALUES (:t, 'OVERSPEED', 'EVERYONE'), (:t, 'TRACKER_SILENT', 'DISPATCH'), (:t, 'POWER_UNPLUG', 'DISPATCH')
                        ON CONFLICT DO NOTHING""")
                .param("t", id).update();
        return get(id);
    }

    @PutMapping("/{id}")
    public Tenant update(@PathVariable long id, @Valid @RequestBody TenantRequest request) {
        Tenant existing = get(id);
        if (existing.internal() && "SUSPENDED".equals(request.status())) {
            throw ApiException.conflict("The internal stock tenant cannot be suspended");
        }
        db.jdbc().sql("UPDATE tenant SET name = :name, status = COALESCE(:status, status) WHERE id = :id")
                .param("name", request.name().trim()).param("status", request.status()).param("id", id).update();
        return get(id);
    }

    @PostMapping("/{id}/users")
    @ResponseStatus(HttpStatus.CREATED)
    public CreatedUser createUser(@PathVariable long id, @Valid @RequestBody TenantUserRequest request) {
        if (get(id).internal()) {
            throw ApiException.badRequest("The internal stock tenant has no client users");
        }
        long userId = db.jdbc().sql("""
                        INSERT INTO app_user (tenant_id, email, display_name, password_hash, role)
                        VALUES (:tenant, :email, :name, :hash, :role) RETURNING id""")
                .param("tenant", id)
                .param("email", request.email().trim())
                .param("name", request.displayName().trim())
                .param("hash", passwords.encode(request.password()))
                .param("role", request.role())
                .query(Long.class).single();
        return new CreatedUser(userId, id, request.email().trim(), request.role());
    }

    /** The client's processing rules; a value that is null takes the default. */
    @GetMapping("/{id}/settings")
    public TenantSettings settings(@PathVariable long id) {
        String stored = db.jdbc().sql("SELECT settings::text FROM tenant WHERE id = :id").param("id", id)
                .query(String.class).optional().orElseThrow(() -> ApiException.notFound("Tenant"));
        try {
            return TenantSettings.parse(json.readTree(stored));
        } catch (JsonProcessingException e) {
            return TenantSettings.parse(null);
        }
    }

    /**
     * Replaces the client's processing rules. They apply to what is processed from now on; with
     * {@code reprocess=true} every tracker the client has now is derived again from its first record, so trips
     * and events already stored follow the new rules too.
     */
    @PutMapping("/{id}/settings")
    public TenantSettings updateSettings(@PathVariable long id, @Valid @RequestBody TenantSettings request,
                                         @RequestParam(defaultValue = "false") boolean reprocess) {
        get(id);
        ObjectNode values = json.createObjectNode();
        put(values, "tripEndIgnitionOffS", request.tripEndIgnitionOffS());
        put(values, "tripGapS", request.tripGapS());
        put(values, "tripMinDistanceM", request.tripMinDistanceM());
        put(values, "tripMinDurationS", request.tripMinDurationS());
        put(values, "defaultSpeedLimitKmh", request.defaultSpeedLimitKmh());
        List<Long> devices = db.tx().execute(status -> {
            db.jdbc().sql("""
                            UPDATE tenant SET settings = (settings - ARRAY['tripEndIgnitionOffS', 'tripGapS',
                                'tripMinDistanceM', 'tripMinDurationS', 'defaultSpeedLimitKmh']) || CAST(:values AS jsonb)
                            WHERE id = :id""")
                    .param("values", values.toString()).param("id", id).update();
            if (!reprocess) {
                return List.<Long>of();
            }
            List<Long> ids = db.jdbc().sql("SELECT id FROM device WHERE tenant_id = :id").param("id", id)
                    .query(Long.class).list();
            ids.forEach(device -> processor.request(device, null, "client settings"));
            return ids;
        });
        devices.forEach(device -> events.publishEvent(new ProcessingScheduler.Wake(device)));
        return settings(id);
    }

    private static void put(ObjectNode node, String key, Integer value) {
        if (value != null) {
            node.put(key, value);
        }
    }
}
