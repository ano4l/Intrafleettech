package com.intrafleettech.ops;

import java.time.Instant;

/**
 * What the platform measured about itself at one moment. A null means "not measured here" (the job is switched
 * off, nothing has happened yet, or the check could not be made), never zero.
 *
 * @param activeTrackers            trackers in service
 * @param reportingTrackers         of those, how many delivered a record within the silence limit
 * @param expectedTrackers          how many should be reporting now: a recent record with ignition on or moving
 * @param secondsSinceRecord        since anything arrived from any tracker
 * @param recordsPerMinute          stored records, averaged over the last few minutes
 * @param forwarderMisses           records the forwarder did not deliver and reconciliation recovered, since start
 * @param secondsSinceForwarderMiss since the last such recovery
 * @param tailerSecondsSinceRun     since reconciliation last completed a run
 * @param tailerSchemaOk            whether the gateway's tables still look as reconciliation expects
 * @param trackersBehind            trackers with records not yet turned into trips and events
 * @param processingLagSeconds      how long the oldest of those records has waited
 * @param refusedRecords            records set aside as unusable, in total
 * @param diskUsedPercent           of the disk that holds the database
 * @param databaseBytes             size of the application's database
 * @param backup                    the nightly backup
 * @param certificate               the public HTTPS certificate
 */
public record HealthSnapshot(
        Instant at,
        int activeTrackers,
        int reportingTrackers,
        int expectedTrackers,
        Long secondsSinceRecord,
        double recordsPerMinute,
        long forwarderMisses,
        Long secondsSinceForwarderMiss,
        Long tailerSecondsSinceRun,
        Boolean tailerSchemaOk,
        Integer trackersBehind,
        Long processingLagSeconds,
        long refusedRecords,
        Integer diskUsedPercent,
        Long databaseBytes,
        Backup backup,
        Certificate certificate
) {

    /**
     * @param lastRun     when a backup last finished, well or badly
     * @param lastOk      whether that one succeeded
     * @param lastSuccess when one last succeeded
     * @param detail      what the last run reported
     */
    public record Backup(Instant lastRun, Boolean lastOk, Instant lastSuccess, Long bytes, String detail) {
        public static final Backup NONE = new Backup(null, null, null, null, null);
    }

    /**
     * @param daysLeft until the certificate expires
     * @param trusted  whether a browser would accept it for this name
     * @param problem  why not, or why the check could not be made
     */
    public record Certificate(String host, Long daysLeft, Boolean trusted, String problem) {
    }
}
