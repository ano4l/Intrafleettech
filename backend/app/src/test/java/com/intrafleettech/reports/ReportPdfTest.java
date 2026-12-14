package com.intrafleettech.reports;

import com.intrafleettech.reports.Reports.Day;
import com.intrafleettech.reports.Reports.DriverRow;
import com.intrafleettech.reports.Reports.Overspeed;
import com.intrafleettech.reports.Reports.Overview;
import com.intrafleettech.reports.Reports.SiteRow;
import com.intrafleettech.reports.Reports.Totals;
import com.intrafleettech.reports.Reports.VehicleRow;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The PDF is read back and its words checked. Each sample is also left in {@code target/} so that a person can
 * look at the layout, which no assertion here judges.
 */
class ReportPdfTest {

    private static final OffsetDateTime MADE = OffsetDateTime.parse("2026-12-12T07:14:00Z");

    private static Overview overview(int vehicles, int days, boolean driving) {
        LocalDate to = LocalDate.of(2026, 12, 11);
        LocalDate from = to.minusDays(days - 1);
        List<Day> perDay = new ArrayList<>();
        long distance = 0;
        int trips = 0;
        for (int i = 0; i < days; i++) {
            // Quiet at weekends, busier towards the end of the period.
            boolean weekend = from.plusDays(i).getDayOfWeek().getValue() > 5;
            long metres = driving ? vehicles * (weekend ? 21_000L : 148_000L + 900L * i) : 0;
            int count = driving ? vehicles * (weekend ? 1 : 3) : 0;
            perDay.add(new Day(from.plusDays(i), driving ? vehicles : 0, count, metres, metres / 16, metres / 160,
                    driving && i % 9 == 0 ? 1 : 0, driving && i % 4 == 0 ? 2 : 0));
            distance += metres;
            trips += count;
        }
        Totals totals = new Totals(driving ? vehicles : 0, vehicles * days, trips, distance, distance / 16, distance / 160,
                driving ? 124 : 0, driving ? days / 9 + 1 : 0, 480, driving ? days / 2 : 0);
        Totals previous = new Totals(driving ? vehicles : 0, vehicles * days, trips - 4, distance * 86 / 100,
                distance / 18, distance / 150, driving ? 118 : 0, driving ? days / 9 + 3 : 0, 720, 0);
        List<VehicleRow> vehicleRows = new ArrayList<>();
        List<DriverRow> driverRows = new ArrayList<>();
        for (int i = 0; i < vehicles; i++) {
            long share = distance / vehicles;
            vehicleRows.add(new VehicleRow(i + 1, String.format("AFH %04d", 4821 + i),
                    i % 5 == 4 ? null : "Freightliner Cascadia tractor unit " + (i + 1), i % 40 == 39, driving ? days : 0,
                    trips / vehicles, share, share / 16, share / 160, driving ? 96 + i % 29 : 0, i % 3, 240, i % 2, i % 4, 0,
                    driving ? MADE.minusHours(i + 1) : null));
            if (driving) {
                driverRows.add(new DriverRow(i == 0 ? 0 : i, i == 0 ? null : "Tendai Moyo-Chikwanha the " + i, days,
                        trips / vehicles, share, share / 16, share / 160, 96 + i % 29, i % 3, 240, i % 2, i % 4, 0,
                        i % 6 == 5 ? null : 0.4 + i % 7 * 0.3));
            }
        }
        List<SiteRow> sites = driving
                ? List.of(new SiteRow(1, "Harare depot", "DEPOT", 2 * days, vehicles, 51_300L * days),
                new SiteRow(2, "Forbes border post", "BORDER_POST", days / 3, Math.min(vehicles, 4), 9_700L * days))
                : List.of();
        List<Overspeed> worst = driving
                ? List.of(new Overspeed(1, 2, "AFH 4822", null, MADE.minusDays(2), 120, 124, 100, "14 km from Harare depot"),
                new Overspeed(2, 1, "AFH 4821", "Tendai Moyo", MADE.minusDays(6), 45, 97.4, 80, "-18.9712, 32.6504"))
                : List.of();
        return new Overview(from, to, "Africa/Harare", MADE, vehicles, totals, previous, perDay, vehicleRows, driverRows,
                sites, worst);
    }

    private record Read(int pages, String text) {
    }

    private static Read read(byte[] file, String sample) throws IOException {
        assertThat(new String(file, 0, 5, java.nio.charset.StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        if (sample != null) {
            Files.createDirectories(Path.of("target"));
            Files.write(Path.of("target", sample), file);
        }
        try (PDDocument document = Loader.loadPDF(file)) {
            return new Read(document.getNumberOfPages(), new PDFTextStripper().getText(document));
        }
    }

    @Test
    void aMonthOfASmallFleetIsOnePageThatSaysWhatTheReportPageSays() throws IOException {
        Read pdf = read(ReportPdf.render(overview(3, 30, true), "Zambezi Haulage"), "report-sample-month.pdf");

        assertThat(pdf.pages()).isEqualTo(1);
        assertThat(pdf.text()).contains("Zambezi Haulage", "12 November 2026 to 11 December 2026", "30 days",
                "Compared with the 30 days before (13 Oct to 11 Nov 2026)", "Africa/Harare", "Made 12 Dec 2026, 09:14",
                "Distance per day", "AFH 4821", "AFH 4822", "AFH 4823", "No driver identified", "Harare depot",
                "Border post", "Worst overspeeds", "124 km/h", "Not identified", "14 km from Harare depot", "2 min", "45 s",
                "Page 1 of 1");
        // 14% fewer kilometres in the period before is a rise of 16.3%.
        assertThat(pdf.text()).contains("(+16%)", "Where");
        // There were no harsh events in the period before: nothing to give a percentage of.
        assertThat(pdf.text()).contains("before: none").doesNotContain("none before");
    }

    @Test
    void aYearOfALargeFleetRunsOverPagesWithItsHeadingsRepeated() throws IOException {
        Overview year = overview(200, 365, true);
        long started = System.nanoTime();
        ReportPdf.render(year, "Zambezi Haulage");
        long first = (System.nanoTime() - started) / 1_000_000;
        started = System.nanoTime();
        byte[] file = ReportPdf.render(year, "Zambezi Haulage");
        long next = (System.nanoTime() - started) / 1_000_000;
        Read pdf = read(file, "report-sample-year.pdf");
        System.out.printf("A year of 200 vehicles: %d pages, %d KB, %d ms (the first in this run: %d ms)%n", pdf.pages(),
                file.length / 1024, next, first);

        assertThat(pdf.pages()).isGreaterThan(5);
        assertThat(pdf.text()).contains("Compared with the 365 days before (12 Dec 2024 to 11 Dec 2025)",
                "the last bar is 1 day", "Distance per week", "Vehicles continued", "Drivers continued",
                "Page " + pdf.pages() + " of " + pdf.pages(), "(archived)");
        for (VehicleRow vehicle : year.vehicles()) {
            assertThat(pdf.text()).contains(vehicle.regNo());
        }
        assertThat(file.length).as("small enough to attach to an email").isLessThan(400 * 1024);
    }

    @Test
    void aPeriodWithNoDrivingSaysSo() throws IOException {
        Read pdf = read(ReportPdf.render(overview(2, 7, false), "Quiet Fleet"), null);

        assertThat(pdf.pages()).isEqualTo(1);
        assertThat(pdf.text()).contains("No driving was recorded in this period.", "No driving in this period.",
                "No visits to a site in this period.", "No overspeeding in this period.", "AFH 4821", "before: none");
        assertThat(pdf.text()).doesNotContain("Where");
    }

    @Test
    void lettersTheFontCannotWriteDoNotStopTheReport() throws IOException {
        Read pdf = read(ReportPdf.render(overview(1, 7, true), "\u017b\u00f3\u0142w Transport \u8fd0\u8f93\nLtd \ud83d\ude9a"), null);

        // The accent goes where the plain letter exists; a letter with no plain form, or another script, is a "?".
        assertThat(pdf.text()).contains("Z\u00f3?w Transport ?? Ltd ?");
    }

    @Test
    void wordsForNumbers() {
        assertThat(ReportPdf.change(116, 100)).isEqualTo("+16%");
        assertThat(ReportPdf.change(96, 100)).isEqualTo("-4.0%");
        assertThat(ReportPdf.change(100, 100)).isEqualTo("no change");
        assertThat(ReportPdf.change(5, 0)).isEqualTo("none before");
        assertThat(ReportPdf.change(0, 0)).isEqualTo("no change");
        assertThat(ReportPdf.duration(45)).isEqualTo("45 s");
        assertThat(ReportPdf.duration(120)).isEqualTo("2 min");
        assertThat(ReportPdf.duration(49_965)).isEqualTo("13 h 53 min");
        assertThat(ReportPdf.duration(4_711_000)).isEqualTo("1,309 h");
        assertThat(ReportPdf.niceStep(0.7)).isEqualTo(1.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(ReportPdf.niceStep(130)).isEqualTo(200.0);
        assertThat(ReportPdf.niceStep(4_100)).isEqualTo(5_000.0);
    }
}
