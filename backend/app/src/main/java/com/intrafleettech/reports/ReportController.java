package com.intrafleettech.reports;

import com.intrafleettech.api.ApiException;
import com.intrafleettech.geofence.Places;
import com.intrafleettech.reports.Reports.Overview;
import com.intrafleettech.reports.Reports.Period;
import com.intrafleettech.reports.Reports.TripLine;
import com.intrafleettech.tenancy.TenantContext;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * Reports for the current client: one overview that a page shows whole, and the same tables as CSV files.
 * Periods are whole days in the client's time zone, {@code from} and {@code to} both included.
 */
@RestController
@RequestMapping("/api/v1/reports")
public class ReportController {

    private static final int EXPORT_PAGE = 2_000;
    private static final DateTimeFormatter LOCAL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Reports reports;
    private final ReportRollup rollup;
    private final ReportInsights insights;

    public ReportController(Reports reports, ReportRollup rollup, ReportInsights insights) {
        this.reports = reports;
        this.rollup = rollup;
        this.insights = insights;
    }

    /** @param question optional; without it the answer is a summary of the period */
    public record InsightRequest(LocalDate from, LocalDate to, @Size(max = 500) String question) {
    }

    /** Whether AI summaries can be asked for, and if not, why. */
    @GetMapping("/insights/status")
    public ReportInsights.Status insightStatus() {
        return insights.status();
    }

    /**
     * A summary of the period written by an AI model, or its answer to a question about the period. Sends the
     * report's figures to the AI provider, so it is off until staff switch it on for the client; costs money, so
     * read-only users cannot start one.
     */
    @PostMapping("/insights")
    @PreAuthorize("hasAnyRole('TENANT_ADMIN', 'DISPATCHER')")
    public ReportInsights.Insight insight(@Valid @RequestBody InsightRequest request) {
        return insights.summarise(read(reports.period(request.from(), request.to())), request.question());
    }

    /** Defaults to the 30 days up to today. */
    @GetMapping("/overview")
    public Overview overview(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                             @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return read(reports.period(from, to));
    }

    /** The overview with its figures brought up to date first, the comparison period included. */
    Overview read(Period period) {
        rollup.refresh(TenantContext.requireTenantId(), period.previous().from(), period.to());
        return reports.overview(period);
    }

    /**
     * The whole report as a PDF: the figures of {@link #overview}, the comparison with the period before, distance
     * over time and the four tables. Built in memory: a year of 200 vehicles is a few pages.
     */
    @GetMapping("/pdf")
    public ResponseEntity<byte[]> pdf(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to)
            throws IOException {
        Period period = reports.period(from, to);
        byte[] file = ReportPdf.render(read(period), reports.clientName());
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"fleet-report-" + period.from() + "-to-" + period.to() + ".pdf\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(file);
    }

    /**
     * One table as a CSV file: {@code vehicles}, {@code drivers}, {@code days}, {@code sites} (from the overview)
     * or {@code trips} (every closed trip of the period, written a page at a time, so a year of a large fleet
     * does not have to fit in memory). Times are in the client's time zone.
     */
    @GetMapping("/export")
    public void export(@RequestParam String table,
                       @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                       @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                       @RequestParam(required = false) Long vehicleId,
                       HttpServletResponse response) throws IOException {
        if (!List.of("vehicles", "drivers", "days", "sites", "trips").contains(table)) {
            throw ApiException.badRequest("table must be vehicles, drivers, days, sites or trips");
        }
        Period period = reports.period(from, to);
        Overview overview = "trips".equals(table) ? null : read(period);
        response.setContentType("text/csv; charset=UTF-8");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"" + table + "-" + period.from() + "-to-" + period.to() + ".csv\"");
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        Writer out = new java.io.OutputStreamWriter(response.getOutputStream(), StandardCharsets.UTF_8);
        out.write('\uFEFF'); // so a spreadsheet opens the file as UTF-8
        switch (table) {
            case "vehicles" -> {
                line(out, "Vehicle", "Name", "Days active", "Trips", "Distance km", "Driving hours", "Idling hours",
                        "Max speed km/h", "Overspeeds", "Overspeed minutes", "Harsh acceleration", "Harsh braking",
                        "Harsh cornering", "Last trip ended");
                for (Reports.VehicleRow row : overview.vehicles()) {
                    line(out, row.regNo(), row.name(), row.daysActive(), row.trips(), km(row.distanceM()),
                            hours(row.durationS() - row.idleS()), hours(row.idleS()), row.maxSpeedKmh(),
                            row.overspeedCount(), minutes(row.overspeedS()), row.harshAcceleration(), row.harshBraking(),
                            row.harshCornering(), local(row.lastTripEnd(), period.zone()));
                }
            }
            case "drivers" -> {
                line(out, "Driver", "Days active", "Trips", "Distance km", "Driving hours", "Idling hours",
                        "Max speed km/h", "Overspeeds", "Overspeed minutes", "Harsh acceleration", "Harsh braking",
                        "Harsh cornering", "Events per 100 km");
                for (Reports.DriverRow row : overview.drivers()) {
                    line(out, row.driverId() == 0 ? "(no driver identified)" : row.name(), row.daysActive(), row.trips(),
                            km(row.distanceM()), hours(row.durationS() - row.idleS()), hours(row.idleS()),
                            row.maxSpeedKmh(), row.overspeedCount(), minutes(row.overspeedS()), row.harshAcceleration(),
                            row.harshBraking(), row.harshCornering(), row.eventsPer100Km());
                }
            }
            case "days" -> {
                line(out, "Day", "Vehicles active", "Trips", "Distance km", "Driving hours", "Idling hours", "Overspeeds",
                        "Harsh events");
                for (Reports.Day row : overview.days()) {
                    line(out, row.day(), row.vehiclesActive(), row.trips(), km(row.distanceM()),
                            hours(row.durationS() - row.idleS()), hours(row.idleS()), row.overspeedCount(), row.harshEvents());
                }
            }
            case "sites" -> {
                line(out, "Site", "Category", "Visits", "Vehicles", "Hours at site");
                for (Reports.SiteRow row : overview.sites()) {
                    line(out, row.name(), row.category(), row.visits(), row.vehicles(), hours(row.dwellS()));
                }
            }
            default -> trips(out, period, vehicleId);
        }
        out.flush();
    }

    private void trips(Writer out, Period period, Long vehicleId) throws IOException {
        line(out, "Start", "End", "Vehicle", "Name", "Driver", "Tag", "From", "To", "Distance km", "Distance from",
                "Minutes", "Idling minutes", "Max speed km/h", "Start lat", "Start lon", "End lat", "End lon");
        Places.Resolver sites = reports.places();
        Instant afterTime = Instant.EPOCH;
        long afterId = 0;
        while (true) {
            List<TripLine> page = reports.tripPage(period, vehicleId, afterTime, afterId, EXPORT_PAGE, sites);
            for (TripLine trip : page) {
                long seconds = trip.endTime().toEpochSecond() - trip.startTime().toEpochSecond();
                line(out, local(trip.startTime(), period.zone()), local(trip.endTime(), period.zone()), trip.regNo(),
                        trip.vehicleName(), trip.driverName(), trip.driverTag(), trip.startPlace(), trip.endPlace(),
                        km(trip.distanceM()), trip.distanceSource(), minutes(seconds), minutes(trip.idleS()),
                        trip.maxSpeedKmh(), trip.startLat(), trip.startLon(), trip.endLat(), trip.endLon());
            }
            if (page.size() < EXPORT_PAGE) {
                return;
            }
            TripLine last = page.getLast();
            afterTime = last.startTime().toInstant();
            afterId = last.id();
            out.flush();
        }
    }

    // ------------------------------------------------------------------------------------------------ CSV

    private static void line(Writer out, Object... cells) throws IOException {
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) {
                out.write(',');
            }
            out.write(cell(cells[i]));
        }
        out.write("\r\n");
    }

    /**
     * Text is quoted when it needs to be, and text that a spreadsheet would run as a formula (a vehicle or driver
     * named "=..." by a client's own user) is made plain text with a leading apostrophe.
     */
    static String cell(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof Number) {
            return value.toString();
        }
        String text = value.toString();
        if (!text.isEmpty() && "=+-@\t\r".indexOf(text.charAt(0)) >= 0) {
            text = "'" + text;
        }
        if (text.indexOf(',') >= 0 || text.indexOf('"') >= 0 || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
            return '"' + text.replace("\"", "\"\"") + '"';
        }
        return text;
    }

    private static String km(long metres) {
        return String.format(Locale.ROOT, "%.1f", metres / 1000.0);
    }

    private static String hours(long seconds) {
        return String.format(Locale.ROOT, "%.2f", Math.max(0, seconds) / 3600.0);
    }

    private static String minutes(long seconds) {
        return String.format(Locale.ROOT, "%.1f", Math.max(0, seconds) / 60.0);
    }

    private static String local(OffsetDateTime time, ZoneId zone) {
        return time == null ? null : LOCAL_TIME.format(time.atZoneSameInstant(zone));
    }
}
