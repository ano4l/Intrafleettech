package com.intrafleettech.ops;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Evaluates the alerts once a minute. It starts late, so the other jobs have each had a first run. */
@Component
@ConditionalOnProperty(prefix = "ift.alerts", name = "enabled", havingValue = "true", matchIfMissing = true)
public class OpsWatch {

    private static final Logger log = LoggerFactory.getLogger(OpsWatch.class);

    private final AlertService alerts;

    public OpsWatch(AlertService alerts) {
        this.alerts = alerts;
    }

    @Scheduled(fixedDelayString = "${ift.alerts.interval:60s}", initialDelayString = "${ift.alerts.initial-delay:PT90S}")
    public void run() {
        try {
            alerts.evaluate();
        } catch (RuntimeException e) {
            // A failing check must not stop the next one. The outside uptime check covers a dead application.
            log.error("Alert evaluation failed; will retry: {}", e.toString());
        }
    }
}
