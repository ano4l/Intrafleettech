package com.intrafleettech.simulator;

import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.codec.Imei;

import java.io.PrintStream;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Command-line simulator. Run with {@code --help} for usage. Each IMEI runs on its own virtual thread and prints
 * one summary line; the exit code is 0 only if every IMEI was accepted and all its records acknowledged.
 */
public final class Main {

    static final String USAGE = """
            Usage: java -jar simulator-all.jar [options]
              --host <host>              server host (default localhost)
              --port <port>              server port (default 5027)
              --imei <15 digits>         tracker IMEI; repeat for several trackers
              --count <N> --imei-prefix <8 digits>
                                         generate N valid IMEIs: prefix + 6-digit index (1..N) + Luhn digit
              --model FMC150|FMC920      device model (default FMC150)
              --route <name|file>        bundled route or GeoJSON file (default harare-beitbridge);
                                         bundled: %s
              --scenario <name>          %s (default NORMAL)
              --golden                   send one golden record (all pilot readings) per IMEI and exit
              --interval <seconds>       record interval (default 30)
              --speedup <factor>         1 = real time, 60 = 1 h per minute, 0 = as fast as possible (default 0)
              --per-packet <N>           records per packet (default 1 when paced, 50 when not)
              --start <ISO instant>      first record time (default: so that the records end now)
              --offline-after <N>        go offline at record N ...
              --offline-minutes <M>      ... for M minutes of record time, then flush the backlog
              --seed <long>              random seed (default 1); combined with each IMEI
              --timeout <seconds>        connect/read timeout (default 10)
              --help
            """.formatted(Route.BUNDLED, List.of(Scenario.values()));

    /** Parsed command line. */
    record Options(String host, int port, List<String> imeis, TrackerModel model, String route, Scenario scenario,
                   boolean golden, int interval, double speedup, int perPacket, Instant start, int offlineAfter,
                   int offlineMinutes, long seed, Duration timeout) {
    }

    private Main() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    /** Runs the CLI and returns the exit code: 0 success, 1 failure or rejection, 2 bad arguments. */
    static int run(String[] args, PrintStream out, PrintStream err) {
        Options options;
        try {
            options = parse(args);
        } catch (HelpRequested e) {
            out.print(USAGE);
            return 0;
        } catch (IllegalArgumentException e) {
            err.println("Error: " + e.getMessage());
            err.print(USAGE);
            return 2;
        }
        Route route;
        try {
            route = options.golden() ? null : Route.resolve(options.route());
        } catch (RuntimeException e) {
            err.println("Error: " + e.getMessage());
            return 2;
        }

        List<Future<Boolean>> results = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String imei : options.imeis()) {
                results.add(executor.submit(() -> runOne(options, route, imei, out)));
            }
        }
        boolean ok = true;
        for (Future<Boolean> result : results) {
            try {
                ok &= result.get();
            } catch (Exception e) {
                ok = false;
            }
        }
        return ok ? 0 : 1;
    }

    private static boolean runOne(Options o, Route route, String imei, PrintStream out) {
        long started = System.nanoTime();
        try (SimulatedTracker tracker = SimulatedTracker.connect(o.host(), o.port(), imei, o.timeout())) {
            if (!tracker.accepted()) {
                print(out, "IMEI %s REJECTED by %s:%d", imei, o.host(), o.port());
                return false;
            }
            if (o.golden()) {
                int ack = tracker.send(List.of(GoldenRecord.allPilotReadings(Instant.now().truncatedTo(ChronoUnit.SECONDS))));
                print(out, "IMEI %s OK golden record sent, ack=%d, %s", imei, ack, elapsed(started));
                return true;
            }
            long seed = o.seed() * 31 + Long.parseLong(imei);
            List<AvlRecord> records = o.start() != null
                    ? ScenarioGenerator.generate(o.scenario(), o.model(), route, o.start(), o.interval(), seed)
                    : ScenarioGenerator.generateEndingAt(o.scenario(), o.model(), route,
                            Instant.now().truncatedTo(ChronoUnit.SECONDS), o.interval(), seed);
            ScenarioRunner.RunOptions runOptions = new ScenarioRunner.RunOptions(o.speedup(), o.perPacket(),
                    o.scenario() == Scenario.DUPLICATES ? Scenario.DUPLICATE_EVERY : 0,
                    o.offlineAfter(), o.offlineMinutes());
            ScenarioRunner.RunReport report = ScenarioRunner.run(tracker, records, runOptions);
            print(out, "IMEI %s OK %s %s on %s: %d records in %d packets, %d duplicate packets, %d commands, %s..%s, %s",
                    imei, o.model(), o.scenario(), route.name(), report.recordsSent(), report.packetsSent(),
                    report.duplicatesSent(), tracker.receivedCommands().size(),
                    records.get(0).timestamp(), records.get(records.size() - 1).timestamp(), elapsed(started));
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            print(out, "IMEI %s FAILED: interrupted", imei);
            return false;
        } catch (Exception e) {
            print(out, "IMEI %s FAILED: %s", imei, e.getMessage() == null ? e.toString() : e.getMessage());
            return false;
        }
    }

    private static String elapsed(long startedNanos) {
        return String.format(Locale.ROOT, "%.1f s", (System.nanoTime() - startedNanos) / 1e9);
    }

    private static void print(PrintStream out, String format, Object... args) {
        String line = String.format(Locale.ROOT, format, args);
        synchronized (out) {
            out.println(line);
        }
    }

    // --------------------------------------------------------------------------------------------- parsing

    static final class HelpRequested extends RuntimeException {
        HelpRequested() {
            super(null, null, false, false);
        }
    }

    static Options parse(String[] args) {
        String host = "localhost";
        int port = 5027;
        List<String> imeis = new ArrayList<>();
        Integer count = null;
        String prefix = null;
        TrackerModel model = TrackerModel.FMC150;
        String route = "harare-beitbridge";
        Scenario scenario = Scenario.NORMAL;
        boolean golden = false;
        int interval = 30;
        double speedup = 0;
        int perPacket = 0;
        Instant start = null;
        Integer offlineAfter = null;
        int offlineMinutes = 0;
        long seed = 1;
        Duration timeout = Duration.ofSeconds(10);

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            String name = arg;
            String inline = null;
            int eq = arg.indexOf('=');
            if (arg.startsWith("--") && eq > 0) {
                name = arg.substring(0, eq);
                inline = arg.substring(eq + 1);
            }
            switch (name) {
                case "--help", "-h" -> throw new HelpRequested();
                case "--golden" -> golden = true;
                default -> {
                    String value = inline;
                    if (value == null) {
                        if (i + 1 >= args.length) {
                            throw new IllegalArgumentException("Missing value for " + name);
                        }
                        value = args[++i];
                    }
                    switch (name) {
                        case "--host" -> host = value;
                        case "--port" -> port = intArg(name, value, 1, 65_535);
                        case "--imei" -> {
                            if (!value.matches("\\d{15}")) {
                                throw new IllegalArgumentException("--imei needs 15 digits: " + value);
                            }
                            imeis.add(value);
                        }
                        case "--count" -> count = intArg(name, value, 1, 999_999);
                        case "--imei-prefix" -> {
                            if (!value.matches("\\d{8}")) {
                                throw new IllegalArgumentException("--imei-prefix needs 8 digits: " + value);
                            }
                            prefix = value;
                        }
                        case "--model" -> {
                            try {
                                model = TrackerModel.valueOf(value.toUpperCase(Locale.ROOT));
                            } catch (IllegalArgumentException e) {
                                throw new IllegalArgumentException("--model must be FMC150 or FMC920: " + value);
                            }
                        }
                        case "--route" -> route = value;
                        case "--scenario" -> scenario = Scenario.parse(value);
                        case "--interval" -> interval = intArg(name, value, 1, 86_400);
                        case "--speedup" -> {
                            try {
                                speedup = Double.parseDouble(value);
                            } catch (NumberFormatException e) {
                                throw new IllegalArgumentException("--speedup needs a number: " + value);
                            }
                        }
                        case "--per-packet" -> perPacket = intArg(name, value, 1, 255);
                        case "--start" -> {
                            try {
                                start = Instant.parse(value);
                            } catch (DateTimeParseException e) {
                                throw new IllegalArgumentException("--start needs an ISO instant such as 2026-01-31T06:00:00Z: " + value);
                            }
                        }
                        case "--offline-after" -> offlineAfter = intArg(name, value, 0, Integer.MAX_VALUE);
                        case "--offline-minutes" -> offlineMinutes = intArg(name, value, 1, 1_000_000);
                        case "--seed" -> {
                            try {
                                seed = Long.parseLong(value);
                            } catch (NumberFormatException e) {
                                throw new IllegalArgumentException("--seed needs an integer: " + value);
                            }
                        }
                        case "--timeout" -> timeout = Duration.ofSeconds(intArg(name, value, 1, 3_600));
                        default -> throw new IllegalArgumentException("Unknown option " + arg);
                    }
                }
            }
        }

        if (count != null || prefix != null) {
            if (count == null || prefix == null) {
                throw new IllegalArgumentException("--count and --imei-prefix go together");
            }
            imeis.addAll(generateImeis(prefix, count));
        }
        if (imeis.isEmpty()) {
            throw new IllegalArgumentException("Give at least one --imei, or --count with --imei-prefix");
        }
        if ((offlineAfter == null) != (offlineMinutes == 0)) {
            throw new IllegalArgumentException("--offline-after and --offline-minutes go together");
        }
        return new Options(host, port, List.copyOf(imeis), model, route, scenario, golden, interval, speedup,
                perPacket, start, offlineAfter == null ? 0 : offlineAfter, offlineMinutes, seed, timeout);
    }

    /** {@code prefix} (8 digits) + zero-padded index 1..count (6 digits) + Luhn check digit. */
    static List<String> generateImeis(String prefix, int count) {
        List<String> result = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            result.add(Imei.withCheckDigit(prefix + String.format(Locale.ROOT, "%06d", i)));
        }
        return result;
    }

    private static int intArg(String name, String value, int min, int max) {
        int parsed;
        try {
            parsed = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " needs an integer: " + value);
        }
        if (parsed < min || parsed > max) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max + ": " + value);
        }
        return parsed;
    }
}
