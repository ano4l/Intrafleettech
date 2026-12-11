package com.intrafleettech.reports;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Adds marked days up in the background, so a report rarely has anything to add up itself. Reports do not depend
 * on this job: each brings its own period up to date before reading.
 */
@Component
@ConditionalOnProperty(prefix = "ift.reports", name = "rollup-enabled", havingValue = "true", matchIfMissing = true)
public class ReportRollupJob {

    private static final Logger log = LoggerFactory.getLogger(ReportRollupJob.class);

    private final ReportRollup rollup;

    public ReportRollupJob(ReportRollup rollup) {
        this.rollup = rollup;
    }

    @Scheduled(fixedDelayString = "${ift.reports.rollup-interval:60s}", initialDelayString = "${ift.reports.rollup-initial-delay:30s}")
    public void run() {
        try {
            int days = 0;
            for (int round = 0; round < 20; round++) {
                int done = rollup.refreshAny(2_000);
                days += done;
                if (done == 0) {
                    break;
                }
            }
            if (days > 0) {
                log.debug("Report rollup: {} client-days added up again", days);
            }
        } catch (RuntimeException e) {
            log.warn("Report rollup failed; the marks stay and are taken on the next run", e);
        }
    }
}
