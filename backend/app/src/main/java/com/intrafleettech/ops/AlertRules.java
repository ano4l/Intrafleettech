package com.intrafleettech.ops;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Decides from one {@link HealthSnapshot} which alerts are firing (progress.md P6-4). Pure: no clock, no database,
 * so every rule is tested without either.
 *
 * <p>A rule that cannot be judged (the measurement is missing) says nothing, and the alert keeps the state it had.
 * A rule whose check is switched off says "not firing", so an alert cannot be left stuck by a change of settings.
 */
public final class AlertRules {

    public static final String NO_RECORDS = "no-records";
    public static final String FORWARDER_MISSES = "forwarder-misses";
    public static final String RECONCILIATION = "reconciliation-stalled";
    public static final String PROCESSING = "processing-behind";
    public static final String DISK = "disk";
    public static final String BACKUP = "backup";
    public static final String CERTIFICATE = "certificate";

    /** One alert's verdict. The title is fixed per alert; the detail carries the numbers. */
    public record Finding(String key, boolean firing, String title, String detail) {
    }

    private AlertRules() {
    }

    /**
     * @param firing the alerts that were firing before this evaluation
     */
    public static List<Finding> evaluate(HealthSnapshot s, AlertProperties p, Set<String> firing) {
        List<Finding> out = new ArrayList<>();
        noRecords(s, p, firing.contains(NO_RECORDS), out);
        forwarderMisses(s, p, out);
        reconciliation(s, p, out);
        processing(s, p, out);
        disk(s, p, out);
        backup(s, p, out);
        certificate(s, p, out);
        return out;
    }

    /**
     * Fires when nothing has arrived while trackers were expected to be reporting, and then stays until a record
     * arrives: the trackers stop being "expected" after a while, and the outage is not over because of that.
     */
    private static void noRecords(HealthSnapshot s, AlertProperties p, boolean was, List<Finding> out) {
        String title = "No records are arriving";
        Long since = s.secondsSinceRecord();
        if (since == null) {
            out.add(new Finding(NO_RECORDS, false, title, "No tracker has reported yet."));
            return;
        }
        boolean silent = since >= p.silence().toSeconds();
        if (silent && (was || s.expectedTrackers() >= p.minExpected())) {
            out.add(new Finding(NO_RECORDS, true, title, "Nothing has arrived from any tracker for " + span(since)
                    + ". " + s.expectedTrackers() + " of " + s.activeTrackers() + " trackers in service were last"
                    + " seen with the ignition on or moving, and should be reporting."));
        } else {
            out.add(new Finding(NO_RECORDS, false, title, silent
                    ? "Nothing for " + span(since) + ", and no tracker is expected to be reporting."
                    : "Records are arriving: the newest came " + span(since) + " ago."));
        }
    }

    private static void forwarderMisses(HealthSnapshot s, AlertProperties p, List<Finding> out) {
        String title = "The gateway's forwarder is missing records";
        Long since = s.secondsSinceForwarderMiss();
        boolean fire = since != null && since < p.missesClearAfter().toSeconds();
        out.add(new Finding(FORWARDER_MISSES, fire, title, fire
                ? "Reconciliation had to recover records the forwarder did not deliver (" + s.forwarderMisses()
                + " since the application started, the last " + span(since) + " ago). Nothing is lost, but the"
                + " direct path is failing and records arrive late."
                : "No record has needed recovering for " + span(p.missesClearAfter().toSeconds()) + "."));
    }

    private static void reconciliation(HealthSnapshot s, AlertProperties p, List<Finding> out) {
        String title = "Reconciliation is not running";
        Long since = s.tailerSecondsSinceRun();
        if (since == null) {
            out.add(new Finding(RECONCILIATION, false, title, "Reconciliation is switched off here."));
        } else if (Boolean.FALSE.equals(s.tailerSchemaOk())) {
            out.add(new Finding(RECONCILIATION, true, title, "The gateway's tables no longer look as expected (was"
                    + " Traccar upgraded?). Records the forwarder misses are not being recovered."));
        } else if (since >= p.tailerStalled().toSeconds()) {
            out.add(new Finding(RECONCILIATION, true, title, "It has not completed a run for " + span(since)
                    + ". Records the forwarder misses are not being recovered."));
        } else {
            out.add(new Finding(RECONCILIATION, false, title, "It last completed a run " + span(since) + " ago."));
        }
    }

    private static void processing(HealthSnapshot s, AlertProperties p, List<Finding> out) {
        String title = "Trips and events are behind";
        Long lag = s.processingLagSeconds();
        if (lag == null) {
            out.add(new Finding(PROCESSING, false, title, "Processing is switched off here."));
            return;
        }
        boolean fire = lag >= p.processingLag().toSeconds();
        out.add(new Finding(PROCESSING, fire, title, fire
                ? s.trackersBehind() + " trackers have records that have waited up to " + span(lag)
                + " to be turned into trips and events. The live map is not affected."
                : "Processing is keeping up."));
    }

    private static void disk(HealthSnapshot s, AlertProperties p, List<Finding> out) {
        if (s.diskUsedPercent() == null) {
            return;
        }
        boolean fire = s.diskUsedPercent() >= p.diskPercent();
        out.add(new Finding(DISK, fire, "The disk is filling up", "The disk is " + s.diskUsedPercent() + "% full"
                + (s.databaseBytes() == null ? "" : "; the database takes " + megabytes(s.databaseBytes()))
                + (fire ? ". The database stops when the disk is full." : ".")));
    }

    private static void backup(HealthSnapshot s, AlertProperties p, List<Finding> out) {
        String title = "The backup is not working";
        if (!p.backupExpected()) {
            out.add(new Finding(BACKUP, false, title, "No backup is expected here."));
            return;
        }
        HealthSnapshot.Backup b = s.backup();
        if (b == null) {
            return;
        }
        if (b.lastSuccess() == null) {
            out.add(new Finding(BACKUP, true, title, b.lastRun() == null ? "No backup has run yet."
                    : "No backup has succeeded yet. The last run failed: " + text(b.detail())));
        } else if (Boolean.FALSE.equals(b.lastOk())) {
            out.add(new Finding(BACKUP, true, title, "The last run failed: " + text(b.detail())
                    + " The newest good backup is from " + b.lastSuccess() + "."));
        } else {
            long age = Duration.between(b.lastSuccess(), s.at()).toSeconds();
            boolean fire = age > p.backupMaxAge().toSeconds();
            out.add(new Finding(BACKUP, fire, title, fire
                    ? "The newest good backup is " + span(age) + " old: the nightly run is not happening."
                    : "The newest backup finished " + span(Math.max(0, age)) + " ago."));
        }
    }

    private static void certificate(HealthSnapshot s, AlertProperties p, List<Finding> out) {
        String title = "The HTTPS certificate needs attention";
        if (p.tlsHost() == null) {
            out.add(new Finding(CERTIFICATE, false, title, "No certificate is watched here."));
            return;
        }
        HealthSnapshot.Certificate c = s.certificate();
        if (c == null || c.daysLeft() == null) {
            return; // could not be read; whether the site answers at all is the outside check's job
        }
        if (Boolean.FALSE.equals(c.trusted())) {
            out.add(new Finding(CERTIFICATE, true, title, "Browsers will not accept the certificate of " + c.host()
                    + ": " + text(c.problem())));
        } else if (c.daysLeft() < p.certificateDays()) {
            out.add(new Finding(CERTIFICATE, true, title, "The certificate of " + c.host() + " expires in "
                    + c.daysLeft() + " days and has not been renewed."));
        } else {
            out.add(new Finding(CERTIFICATE, false, title, "The certificate of " + c.host() + " is valid for another "
                    + c.daysLeft() + " days."));
        }
    }

    /** A duration the way a person says it: 45 seconds, 7 minutes, 3 hours, 2 days. */
    static String span(long seconds) {
        if (seconds < 90) {
            return seconds + " seconds";
        }
        if (seconds < 90 * 60) {
            return Math.round(seconds / 60.0) + " minutes";
        }
        if (seconds < 48 * 3600) {
            return Math.round(seconds / 3600.0) + " hours";
        }
        return Math.round(seconds / 86400.0) + " days";
    }

    private static String megabytes(long bytes) {
        return bytes >= 1L << 30 ? String.format("%.1f GB", bytes / (double) (1L << 30)) : (bytes >> 20) + " MB";
    }

    private static String text(String detail) {
        String t = detail == null || detail.isBlank() ? "no reason given" : detail.strip();
        return t.endsWith(".") ? t : t + ".";
    }
}
