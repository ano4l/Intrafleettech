package com.intrafleettech.registry;

import com.intrafleettech.api.ApiException;
import com.intrafleettech.config.DataSourceConfig.TenantDb;
import com.intrafleettech.tenancy.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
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
import java.util.Locale;

/**
 * Driver tags (iButton keys or 1-Wire cards) and which driver holds each. Tags can be registered in advance;
 * tags first seen on a tracker are created automatically with no driver (Phase 3).
 */
@RestController
@RequestMapping("/api/v1/tags")
public class TagController {

    private final Tags tags;

    public TagController(Tags tags) {
        this.tags = tags;
    }

    public record Tag(long id, String tagId, Long driverId, String driverName, OffsetDateTime firstSeen,
                      OffsetDateTime lastSeen, OffsetDateTime createdAt) {
    }

    public record TagRequest(@NotBlank @Pattern(regexp = "(?i)^[0-9A-F]{16}$", message = "must be 16 hex characters")
                             String tagId, Long driverId) {
    }

    public record AssignRequest(Long driverId) {
    }

    @GetMapping
    public List<Tag> list(@RequestParam(defaultValue = "false") boolean unassigned) {
        return tags.list(unassigned);
    }

    @GetMapping("/{id}")
    public Tag get(@PathVariable long id) {
        return tags.get(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyRole('TENANT_ADMIN', 'DISPATCHER')")
    public Tag create(@Valid @RequestBody TagRequest request) {
        return tags.create(request);
    }

    @PutMapping("/{id}/driver")
    @PreAuthorize("hasAnyRole('TENANT_ADMIN', 'DISPATCHER')")
    public Tag assign(@PathVariable long id, @RequestBody AssignRequest request) {
        return tags.assign(id, request.driverId());
    }

    @Service
    @Transactional
    public static class Tags {

        private static final String SELECT = """
                SELECT t.id, t.tag_id, t.driver_id, d.name AS driver_name, t.first_seen, t.last_seen, t.created_at
                FROM driver_tag t LEFT JOIN driver d ON d.tenant_id = t.tenant_id AND d.id = t.driver_id
                WHERE t.tenant_id = :tenant""";

        private final TenantDb db;

        public Tags(TenantDb db) {
            this.db = db;
        }

        @Transactional(readOnly = true)
        public List<Tag> list(boolean unassignedOnly) {
            return db.jdbc().sql(SELECT + (unassignedOnly ? " AND t.driver_id IS NULL" : "") + " ORDER BY t.tag_id")
                    .param("tenant", TenantContext.requireTenantId())
                    .query(Tag.class).list();
        }

        @Transactional(readOnly = true)
        public Tag get(long id) {
            return db.jdbc().sql(SELECT + " AND t.id = :id")
                    .param("tenant", TenantContext.requireTenantId()).param("id", id)
                    .query(Tag.class).optional().orElseThrow(() -> ApiException.notFound("Tag"));
        }

        public Tag create(TagRequest request) {
            long tenant = TenantContext.requireTenantId();
            requireDriver(tenant, request.driverId());
            long id = db.jdbc().sql("INSERT INTO driver_tag (tenant_id, tag_id, driver_id) VALUES (:tenant, :tag, :driver) RETURNING id")
                    .param("tenant", tenant)
                    .param("tag", request.tagId().toUpperCase(Locale.ROOT))
                    .param("driver", request.driverId())
                    .query(Long.class).single();
            return get(id);
        }

        /**
         * Gives the tag to a driver (or to nobody). Trips and events that carry the tag and have no driver yet get
         * this one: the tag was unknown when they were recorded. Those already attributed keep their driver, so
         * handing a tag on to someone else does not rewrite who drove in the past.
         *
         * <p>The engine holds a tag's row while it writes trips that carry the tag, and this takes the same row
         * first: every trip is therefore written either before this (and updated here) or after it (with the new
         * driver).
         */
        public Tag assign(long id, Long driverId) {
            long tenant = TenantContext.requireTenantId();
            requireDriver(tenant, driverId);
            db.jdbc().sql("SET LOCAL lock_timeout = '5s'").update();
            String tag = db.jdbc().sql("""
                            UPDATE driver_tag SET driver_id = :driver WHERE tenant_id = :tenant AND id = :id
                            RETURNING tag_id""")
                    .param("driver", driverId).param("tenant", tenant).param("id", id)
                    .query(String.class).optional().orElseThrow(() -> ApiException.notFound("Tag"));
            if (driverId != null) {
                db.jdbc().sql("""
                                UPDATE trip SET driver_id = :driver
                                WHERE tenant_id = :tenant AND driver_tag = :tag AND driver_id IS NULL""")
                        .param("driver", driverId).param("tenant", tenant).param("tag", tag).update();
                db.jdbc().sql("""
                                UPDATE event SET driver_id = :driver
                                WHERE tenant_id = :tenant AND driver_tag = :tag AND driver_id IS NULL""")
                        .param("driver", driverId).param("tenant", tenant).param("tag", tag).update();
            }
            return get(id);
        }

        private void requireDriver(long tenant, Long driverId) {
            if (driverId == null) {
                return;
            }
            boolean exists = db.jdbc().sql("""
                            SELECT EXISTS (SELECT 1 FROM driver WHERE tenant_id = :tenant AND id = :id AND archived_at IS NULL)""")
                    .param("tenant", tenant).param("id", driverId).query(Boolean.class).single();
            if (!exists) {
                throw ApiException.notFound("Driver");
            }
        }
    }
}
