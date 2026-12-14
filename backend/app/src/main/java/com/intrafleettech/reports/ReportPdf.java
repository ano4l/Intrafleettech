package com.intrafleettech.reports;

import com.intrafleettech.reports.Reports.Day;
import com.intrafleettech.reports.Reports.Overview;
import com.intrafleettech.reports.Reports.Totals;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A report as an A4 document: the same figures as the Reports page ({@link Overview}), laid out for printing and
 * for sending. It only draws what it is given, so a scheduled job can use it as well as the API.
 *
 * <p>Text is set in Helvetica, one of the fonts every PDF reader has, so no font file is shipped or embedded. That
 * font covers Western European letters only: a letter outside it is written without its accent where that helps,
 * otherwise as "?".
 */
public final class ReportPdf {

    private static final float WIDTH = PDRectangle.A4.getWidth();
    private static final float HEIGHT = PDRectangle.A4.getHeight();
    private static final float MARGIN = 42;
    private static final float LEFT = MARGIN;
    private static final float RIGHT = WIDTH - MARGIN;
    private static final float INNER = RIGHT - LEFT;
    /** Only the page footer is drawn below this. */
    private static final float FLOOR = MARGIN + 22;
    private static final float ROW = 15;

    private static final Color INK = new Color(0x172033);
    private static final Color INK_2 = new Color(0x39455a);
    private static final Color MUTED = new Color(0x667085);
    private static final Color LINE = new Color(0xc9d1dc);
    private static final Color SOFT = new Color(0xe6eaf0);
    private static final Color BLUE = new Color(0x244fc7);

    /** Above this many days the chart adds the days up by week, so a year is 53 bars and not 366. */
    private static final int DAILY_BARS = 62;

    private static final DateTimeFormatter LONG_DAY = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.UK);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK);
    private static final DateTimeFormatter SHORT_DAY = DateTimeFormatter.ofPattern("d MMM", Locale.UK);
    private static final DateTimeFormatter MOMENT = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.UK);
    private static final DateTimeFormatter SHORT_MOMENT = DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.UK);

    private ReportPdf() {
    }

    /** @param client the client's name, for the heading and the footer of every page */
    public static byte[] render(Overview overview, String client) throws IOException {
        try (PDDocument document = new PDDocument()) {
            ZoneId zone = zone(overview.timezone());
            String period = DAY.format(overview.from()) + " to " + DAY.format(overview.to());
            document.getDocumentInformation().setTitle("Fleet report: " + client + ", " + period);
            document.getDocumentInformation().setCreator("Intrafleettech");

            Sheet sheet = new Sheet(document);
            heading(sheet, overview, client, zone);
            figures(sheet, overview);
            chart(sheet, overview);
            vehicles(sheet, overview);
            drivers(sheet, overview);
            sites(sheet, overview);
            overspeeds(sheet, overview, zone);
            sheet.footers(client + " \u00b7 " + period);

            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            document.save(out);
            return out.toByteArray();
        }
    }

    // --------------------------------------------------------------------------------------------- the parts

    private static void heading(Sheet s, Overview o, String client, ZoneId zone) throws IOException {
        long days = ChronoUnit.DAYS.between(o.from(), o.to()) + 1;
        s.text("FLEET REPORT", LEFT, s.y - 8, s.bold, 8, BLUE);
        s.y -= 16;
        s.text(s.fit(client, s.bold, 20, INNER), LEFT, s.y - 17, s.bold, 20, INK);
        s.y -= 28;
        s.text(LONG_DAY.format(o.from()) + " to " + LONG_DAY.format(o.to()) + " \u00b7 " + plural(days, "day"),
                LEFT, s.y - 10, s.regular, 11, INK_2);
        s.y -= 17;
        LocalDate before = o.from().minusDays(days);
        LocalDate until = o.from().minusDays(1);
        s.text("Compared with the " + plural(days, "day") + " before ("
                        + (before.getYear() == until.getYear() ? SHORT_DAY : DAY).format(before) + " to "
                        + DAY.format(until) + "). Days are counted in " + o.timezone() + " time. Made "
                        + MOMENT.format(o.generatedAt().atZoneSameInstant(zone)) + ".",
                LEFT, s.y - 8, s.regular, 8, MUTED);
        s.y -= 16;
        s.line(LEFT, RIGHT, s.y, LINE, 0.8f);
        s.y -= 14;
    }

    private static void figures(Sheet s, Overview o) throws IOException {
        Totals now = o.totals();
        Totals was = o.previous();
        long driving = now.durationS() - now.idleS();
        long drivingBefore = was.durationS() - was.idleS();
        String[][] tiles = {
                {"Distance", km0(now.distanceM()) + " km", before(km0(was.distanceM()) + " km", now.distanceM(), was.distanceM())},
                {"Trips", whole(now.trips()), before(whole(was.trips()), now.trips(), was.trips())},
                {"Driving time", duration(driving), before(duration(drivingBefore), driving, drivingBefore)},
                {"Idling time", duration(now.idleS()), before(duration(was.idleS()), now.idleS(), was.idleS())},
                {"Vehicles used", now.vehiclesActive() + " of " + o.vehiclesTotal(), "before: " + was.vehiclesActive()},
                {"Top speed", speed(now.maxSpeedKmh()), "before: " + speed(was.maxSpeedKmh())},
                {"Overspeeds", whole(now.overspeedCount()),
                        before(whole(was.overspeedCount()), now.overspeedCount(), was.overspeedCount())},
                {"Harsh events", whole(now.harshEvents()), before(whole(was.harshEvents()), now.harshEvents(), was.harshEvents())},
        };
        float tile = INNER / 4;
        for (int i = 0; i < tiles.length; i++) {
            float x = LEFT + (i % 4) * tile;
            float top = s.y - (i / 4) * 50f;
            s.text(tiles[i][0].toUpperCase(Locale.ROOT), x, top - 8, s.bold, 7, MUTED);
            s.text(s.fit(tiles[i][1], s.bold, 15, tile - 8), x, top - 26, s.bold, 15, INK);
            s.text(s.fit(tiles[i][2], s.regular, 7.5f, tile - 8), x, top - 38, s.regular, 7.5f, MUTED);
        }
        s.y -= 100;
        s.line(LEFT, RIGHT, s.y, SOFT, 0.8f);
        s.y -= 16;
    }

    private record Bar(LocalDate first, double km) {
    }

    /** Distance over the period: one bar a day, or one a week for a long period. One measure, one axis from zero. */
    private static void chart(Sheet s, Overview o) throws IOException {
        List<Day> days = o.days();
        boolean weekly = days.size() > DAILY_BARS;
        List<Bar> bars = new ArrayList<>();
        for (int i = 0; i < days.size(); i += weekly ? 7 : 1) {
            double km = 0;
            for (int j = i; j < Math.min(days.size(), i + (weekly ? 7 : 1)); j++) {
                km += days.get(j).distanceM() / 1000.0;
            }
            bars.add(new Bar(days.get(i).day(), km));
        }
        float plot = 112;
        s.need(18 + plot + 30);
        s.text(weekly ? "Distance per week" : "Distance per day", LEFT, s.y - 10, s.bold, 11, INK);
        int over = days.size() % 7;
        s.text("km" + (weekly ? ", weeks of seven days from " + SHORT_DAY.format(o.from())
                        + (over == 0 ? "" : "; the last bar is " + plural(over, "day")) : ""),
                LEFT + s.width(weekly ? "Distance per week" : "Distance per day", s.bold, 11) + 8, s.y - 10, s.regular, 8, MUTED);
        s.y -= 24;
        double most = bars.stream().mapToDouble(Bar::km).max().orElse(0);
        if (most <= 0) {
            s.text("No driving was recorded in this period.", LEFT, s.y - 9, s.regular, 9, MUTED);
            s.y -= 28;
            return;
        }
        double step = niceStep(most / 4);
        int steps = (int) Math.ceil(most / step - 1e-9);
        double top = steps * step;
        float left = LEFT + 34;
        float bottom = s.y - plot;
        for (int k = 0; k <= steps; k++) {
            float y = bottom + (float) (plot * k * step / top);
            s.line(left, RIGHT, y, k == 0 ? LINE : SOFT, k == 0 ? 0.8f : 0.5f);
            s.right(step < 1 ? String.format(Locale.UK, "%.1f", k * step) : whole(Math.round(k * step)), left - 6, y - 2.5f,
                    s.regular, 7.5f, MUTED);
        }
        float slot = (RIGHT - left) / bars.size();
        float gap = slot > 6 ? 2 : slot > 3 ? 1 : 0.4f;
        int tallest = 0;
        for (int i = 0; i < bars.size(); i++) {
            double km = bars.get(i).km();
            if (km > 0) {
                s.box(left + i * slot + gap / 2, bottom, slot - gap, Math.max(0.8f, (float) (plot * km / top)), BLUE);
            }
            if (km > bars.get(tallest).km()) {
                tallest = i;
            }
        }
        // The tallest bar says its own value; the axis carries the rest.
        String peak = km0(Math.round(bars.get(tallest).km() * 1000));
        float peakX = left + tallest * slot + slot / 2 - s.width(peak, s.bold, 7.5f) / 2;
        s.text(peak, Math.max(left, Math.min(RIGHT - s.width(peak, s.bold, 7.5f), peakX)),
                bottom + (float) (plot * bars.get(tallest).km() / top) + 3, s.bold, 7.5f, INK);
        int[] labelled = bars.size() < 3 ? new int[]{0} : new int[]{0, bars.size() / 2, bars.size() - 1};
        for (int i : labelled) {
            String label = SHORT_DAY.format(bars.get(i).first());
            float x = left + i * slot + slot / 2 - s.width(label, s.regular, 7.5f) / 2;
            s.text(label, Math.max(left, Math.min(RIGHT - s.width(label, s.regular, 7.5f), x)), bottom - 11, s.regular, 7.5f,
                    MUTED);
        }
        s.y = bottom - 32;
    }

    private static void vehicles(Sheet s, Overview o) throws IOException {
        List<String[]> rows = new ArrayList<>();
        for (Reports.VehicleRow v : o.vehicles()) {
            rows.add(new String[]{v.regNo(), (v.name() == null ? "" : v.name()) + (v.archived() ? " (archived)" : ""),
                    whole(v.daysActive()), whole(v.trips()), km1(v.distanceM()), hours(v.durationS() - v.idleS()),
                    hours(v.idleS()), whole(Math.round(v.maxSpeedKmh())), whole(v.overspeedCount()),
                    whole(v.harshAcceleration() + v.harshBraking() + v.harshCornering())});
        }
        table(s, "Vehicles", plural(rows.size(), "vehicle"), List.of(new Col("Vehicle", 70, false), new Col("Name", 117, false),
                        new Col("Days", 30, true), new Col("Trips", 34, true), new Col("km", 50, true),
                        new Col("Driving h", 46, true), new Col("Idling h", 42, true), new Col("Top km/h", 42, true),
                        new Col("Overspeeds", 50, true), new Col("Harsh", 30, true)),
                rows, "This client has no vehicles.", null);
    }

    private static void drivers(Sheet s, Overview o) throws IOException {
        List<String[]> rows = new ArrayList<>();
        for (Reports.DriverRow d : o.drivers()) {
            rows.add(new String[]{d.driverId() == 0 ? "No driver identified" : d.name(), whole(d.daysActive()),
                    whole(d.trips()), km1(d.distanceM()), hours(d.durationS() - d.idleS()),
                    whole(Math.round(d.maxSpeedKmh())), whole(d.overspeedCount()),
                    whole(d.harshAcceleration() + d.harshBraking() + d.harshCornering()),
                    d.eventsPer100Km() == null ? "" : String.format(Locale.UK, "%.1f", d.eventsPer100Km())});
        }
        table(s, "Drivers", null, List.of(new Col("Driver", 138, false), new Col("Days", 36, true),
                        new Col("Trips", 40, true), new Col("km", 58, true), new Col("Driving h", 54, true),
                        new Col("Top km/h", 50, true), new Col("Overspeeds", 56, true), new Col("Harsh", 34, true),
                        new Col("Per 100 km", 45, true)),
                rows, "No driving in this period.",
                "Per 100 km: overspeeds and harsh events for every 100 km driven; left empty under 10 km.");
    }

    private static void sites(Sheet s, Overview o) throws IOException {
        List<String[]> rows = new ArrayList<>();
        for (Reports.SiteRow site : o.sites()) {
            rows.add(new String[]{site.name(), label(site.category()), whole(site.visits()), whole(site.vehicles()),
                    hours(site.dwellS())});
        }
        table(s, "Sites", "visits that began in the period", List.of(new Col("Site", 220, false), new Col("Kind", 90, false),
                        new Col("Visits", 60, true), new Col("Vehicles", 60, true), new Col("Hours there", 81, true)),
                rows, "No visits to a site in this period.", null);
    }

    private static void overspeeds(Sheet s, Overview o, ZoneId zone) throws IOException {
        List<String[]> rows = new ArrayList<>();
        for (Reports.Overspeed e : o.worstOverspeeds()) {
            rows.add(new String[]{SHORT_MOMENT.format(e.startTime().atZoneSameInstant(zone)), e.regNo(),
                    e.driverName() == null ? "Not identified" : e.driverName(), speed(e.maxSpeedKmh()),
                    String.valueOf(e.limitKmh()), duration(e.durationS()), e.place() == null ? "" : e.place()});
        }
        // "Where" is known only near one of the client's sites; with none known the column is left out.
        boolean placed = rows.stream().anyMatch(row -> !row[6].isEmpty());
        List<Col> cols = new ArrayList<>(List.of(new Col("When", 92, false), new Col("Vehicle", 66, false),
                new Col("Driver", placed ? 100 : 215, false), new Col("Speed", 52, true), new Col("Limit", 36, true),
                new Col("For", 50, true)));
        if (placed) {
            cols.add(new Col("Where", 115, false));
        }
        table(s, "Worst overspeeds", "furthest over the limit first", cols, rows, "No overspeeding in this period.", null);
    }

    // --------------------------------------------------------------------------------------------- tables

    private record Col(String title, float width, boolean right) {
    }

    private static void table(Sheet s, String title, String note, List<Col> cols, List<String[]> rows, String empty,
                              String footnote) throws IOException {
        // A heading is never left alone at the foot of a page.
        s.need(18 + 14 + ROW * Math.min(Math.max(rows.size(), 1), 3));
        title(s, title, note);
        if (rows.isEmpty()) {
            s.text(empty, LEFT, s.y - 9, s.regular, 9, MUTED);
            s.y -= 30;
            return;
        }
        head(s, cols);
        for (String[] row : rows) {
            if (s.y - ROW < FLOOR) {
                s.page();
                title(s, title, "continued");
                head(s, cols);
            }
            float x = LEFT;
            for (int i = 0; i < cols.size(); i++) {
                Col col = cols.get(i);
                float inset = inset(cols, i);
                String cell = s.fit(row[i], s.regular, 8.5f, col.width() - inset - 4);
                if (col.right()) {
                    s.right(cell, x + col.width() - 2, s.y - 10.5f, s.regular, 8.5f, INK);
                } else {
                    s.text(cell, x + inset, s.y - 10.5f, s.regular, 8.5f, i == 0 ? INK : INK_2);
                }
                x += col.width();
            }
            s.y -= ROW;
            s.line(LEFT, RIGHT, s.y, SOFT, 0.5f);
        }
        if (footnote != null) {
            s.text(footnote, LEFT, s.y - 11, s.regular, 7.5f, MUTED);
            s.y -= 12;
        }
        s.y -= 20;
    }

    /** Where a left-aligned column starts: clear of the figures of a right-aligned column before it. */
    private static float inset(List<Col> cols, int i) {
        return i > 0 && cols.get(i - 1).right() ? 12 : 2;
    }

    private static void title(Sheet s, String title, String note) throws IOException {
        s.text(title, LEFT, s.y - 10, s.bold, 11, INK);
        if (note != null) {
            s.text(note, LEFT + s.width(title, s.bold, 11) + 8, s.y - 10, s.regular, 8, MUTED);
        }
        s.y -= 18;
    }

    private static void head(Sheet s, List<Col> cols) throws IOException {
        float x = LEFT;
        for (int i = 0; i < cols.size(); i++) {
            Col col = cols.get(i);
            if (col.right()) {
                s.right(col.title(), x + col.width() - 2, s.y - 9, s.bold, 7.5f, MUTED);
            } else {
                s.text(col.title(), x + inset(cols, i), s.y - 9, s.bold, 7.5f, MUTED);
            }
            x += col.width();
        }
        s.y -= 14;
        s.line(LEFT, RIGHT, s.y, LINE, 0.8f);
    }

    // --------------------------------------------------------------------------------------------- words

    private static ZoneId zone(String name) {
        try {
            return ZoneId.of(name);
        } catch (DateTimeException e) {
            return ZoneOffset.UTC;
        }
    }

    private static String whole(long n) {
        return String.format(Locale.UK, "%,d", n);
    }

    private static String plural(long n, String one) {
        return whole(n) + " " + one + (n == 1 ? "" : "s");
    }

    private static String km0(long metres) {
        return String.format(Locale.UK, metres < 100_000 ? "%,.1f" : "%,.0f", metres / 1000.0);
    }

    private static String km1(long metres) {
        return String.format(Locale.UK, "%,.1f", metres / 1000.0);
    }

    private static String hours(long seconds) {
        return String.format(Locale.UK, "%,.1f", Math.max(0, seconds) / 3600.0);
    }

    private static String speed(double kmh) {
        return whole(Math.round(kmh)) + " km/h";
    }

    /** "45 s", "12 min", "13 h 52 min"; from 100 hours on, whole hours: "1,309 h". */
    static String duration(long seconds) {
        long s = Math.max(0, seconds);
        if (s < 60) {
            return s + " s";
        }
        long minutes = Math.round(s / 60.0);
        if (minutes >= 6_000) {
            return whole(Math.round(s / 3600.0)) + " h";
        }
        return minutes < 60 ? minutes + " min" : minutes / 60 + " h " + minutes % 60 + " min";
    }

    /** "before: 1,100 km (+16%)"; "before: none" when there was nothing to compare with. */
    private static String before(String was, long now, long before) {
        return before == 0 ? "before: none" : "before: " + was + " (" + change(now, before) + ")";
    }

    static String change(long now, long before) {
        if (before == 0) {
            return now == 0 ? "no change" : "none before";
        }
        double percent = (now - before) * 100.0 / before;
        if (Math.abs(percent) < 0.05) {
            return "no change";
        }
        return String.format(Locale.UK, Math.abs(percent) < 10 ? "%+.1f%%" : "%+,.0f%%", percent);
    }

    /** "CUSTOMER_SITE" as "Customer site". */
    private static String label(String code) {
        if (code == null || code.isEmpty()) {
            return "";
        }
        String words = code.replace('_', ' ').toLowerCase(Locale.ROOT);
        return Character.toUpperCase(words.charAt(0)) + words.substring(1);
    }

    /** The step between axis lines: 1, 2 or 5 times a power of ten. */
    static double niceStep(double rough) {
        double power = Math.pow(10, Math.floor(Math.log10(rough)));
        double fraction = rough / power;
        return (fraction <= 1 ? 1 : fraction <= 2 ? 2 : fraction <= 5 ? 5 : 10) * power;
    }

    // --------------------------------------------------------------------------------------------- the page

    /** The pages of one document and where the next thing goes on the current one ({@code y}, from the bottom). */
    private static final class Sheet {

        private final PDDocument document;
        private final List<PDPage> pages = new ArrayList<>();
        final PDFont regular = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
        final PDFont bold = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
        private PDPageContentStream stream;
        float y;

        Sheet(PDDocument document) throws IOException {
            this.document = document;
            page();
        }

        void page() throws IOException {
            if (stream != null) {
                stream.close();
            }
            PDPage page = new PDPage(PDRectangle.A4);
            document.addPage(page);
            pages.add(page);
            stream = new PDPageContentStream(document, page);
            y = HEIGHT - MARGIN;
        }

        /** Starts a new page when what comes next does not fit on this one. */
        void need(float height) throws IOException {
            if (y - height < FLOOR) {
                page();
            }
        }

        float width(String text, PDFont font, float size) throws IOException {
            return font.getStringWidth(clean(text)) / 1000f * size;
        }

        /** The text, cut short with "..." when it is wider than {@code max}. */
        String fit(String text, PDFont font, float size, float max) throws IOException {
            String clean = clean(text);
            if (width(clean, font, size) <= max) {
                return clean;
            }
            while (clean.length() > 1 && width(clean + "...", font, size) > max) {
                clean = clean.substring(0, clean.length() - 1);
            }
            return clean.stripTrailing() + "...";
        }

        void text(String text, float x, float baseline, PDFont font, float size, Color color) throws IOException {
            String clean = clean(text);
            if (clean.isEmpty()) {
                return;
            }
            draw(stream, clean, x, baseline, font, size, color);
        }

        void right(String text, float right, float baseline, PDFont font, float size, Color color) throws IOException {
            text(text, right - width(text, font, size), baseline, font, size, color);
        }

        void line(float from, float to, float at, Color color, float width) throws IOException {
            stream.setStrokingColor(color);
            stream.setLineWidth(width);
            stream.moveTo(from, at);
            stream.lineTo(to, at);
            stream.stroke();
        }

        void box(float x, float bottom, float width, float height, Color color) throws IOException {
            stream.setNonStrokingColor(color);
            stream.addRect(x, bottom, width, height);
            stream.fill();
        }

        /** Closes the last page and writes "Page n of N" on every page, which is only known now. */
        void footers(String left) throws IOException {
            stream.close();
            stream = null;
            for (int i = 0; i < pages.size(); i++) {
                try (PDPageContentStream footer = new PDPageContentStream(document, pages.get(i),
                        PDPageContentStream.AppendMode.APPEND, true, true)) {
                    String page = "Page " + (i + 1) + " of " + pages.size();
                    draw(footer, fit(left, regular, 7.5f, INNER - 80), LEFT, MARGIN - 8, regular, 7.5f, MUTED);
                    draw(footer, page, RIGHT - width(page, regular, 7.5f), MARGIN - 8, regular, 7.5f, MUTED);
                }
            }
        }

        private static void draw(PDPageContentStream on, String text, float x, float baseline, PDFont font, float size,
                                 Color color) throws IOException {
            on.beginText();
            on.setFont(font, size);
            on.setNonStrokingColor(color);
            on.newLineAtOffset(x, baseline);
            on.showText(text);
            on.endText();
        }

        /** Text the font can write: control characters become spaces, unknown letters lose their accent or become "?". */
        String clean(String text) {
            if (text == null || text.isEmpty()) {
                return "";
            }
            String plain = text.replaceAll("\\p{Cntrl}+", " ");
            if (writable(plain)) {
                return plain;
            }
            StringBuilder out = new StringBuilder(plain.length());
            plain.codePoints().forEach(point -> {
                String letter = new String(Character.toChars(point));
                if (writable(letter)) {
                    out.append(letter);
                } else {
                    String bare = Normalizer.normalize(letter, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
                    out.append(!bare.isEmpty() && writable(bare) ? bare : "?");
                }
            });
            return out.toString();
        }

        private boolean writable(String text) {
            try {
                regular.encode(text);
                return true;
            } catch (IllegalArgumentException | IOException e) {
                return false;
            }
        }
    }
}
