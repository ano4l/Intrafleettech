package com.intrafleettech.platform;

import com.intrafleettech.api.ApiException;
import com.intrafleettech.config.DataSourceConfig.SystemDb;
import com.intrafleettech.reports.ReportRollup;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.DateTimeException;
import java.time.ZoneId;

/**
 * Staff settings for a client's reports: the time zone a report's "day" is counted in, and whether the client's
 * report figures may be sent to the AI provider for summaries.
 */
@RestController
@RequestMapping("/api/v1/platform/tenants/{id}/reporting")
public class PlatformReportingController {

    /** @param aiReports true: the client's users may ask for AI summaries of their reports */
    public record Reporting(String timezone, boolean aiReports) {
    }

    /** Fields left out stay as they are. */
    public record ReportingRequest(@Size(max = 60) String timezone, Boolean aiReports) {
    }

    private final SystemDb db;
    private final ReportRollup rollup;

    public PlatformReportingController(SystemDb db, ReportRollup rollup) {
        this.db = db;
        this.rollup = rollup;
    }

    @GetMapping
    public Reporting get(@PathVariable long id) {
        return db.jdbc().sql("SELECT timezone, ai_reports FROM tenant WHERE id = :id AND NOT internal").param("id", id)
                .query(Reporting.class).optional().orElseThrow(() -> ApiException.notFound("Client"));
    }

    @PutMapping
    public Reporting update(@PathVariable long id, @Valid @RequestBody ReportingRequest request) {
        Reporting before = get(id);
        String timezone = before.timezone();
        if (request.timezone() != null && !request.timezone().isBlank()) {
            try {
                // A region name such as Africa/Harare: an offset alone would be wrong for half the year elsewhere.
                timezone = ZoneId.of(request.timezone().trim()).getId();
            } catch (DateTimeException e) {
                throw ApiException.badRequest("Unknown time zone; use a name such as Africa/Harare");
            }
            boolean known = db.jdbc().sql("SELECT EXISTS (SELECT 1 FROM pg_timezone_names WHERE name = :tz)")
                    .param("tz", timezone).query(Boolean.class).single();
            if (!known) {
                throw ApiException.badRequest("Unknown time zone; use a name such as Africa/Harare");
            }
        }
        db.jdbc().sql("UPDATE tenant SET timezone = :tz, ai_reports = :ai WHERE id = :id")
                .param("tz", timezone).param("ai", request.aiReports() == null ? before.aiReports() : request.aiReports())
                .param("id", id).update();
        if (!timezone.equals(before.timezone())) {
            // Every day now starts and ends at another moment: all of them are added up again.
            rollup.rebuild(id);
        }
        return get(id);
    }
}
