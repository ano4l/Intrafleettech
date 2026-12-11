package com.intrafleettech.notify;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/** Empties the alert queue every few seconds and, once an hour, deletes alerts past their keeping time. */
@Component
@ConditionalOnProperty(prefix = "ift.notify", name = "enabled", havingValue = "true", matchIfMissing = true)
public class NotificationJob {

    private static final Logger log = LoggerFactory.getLogger(NotificationJob.class);

    private final NotificationDispatcher dispatcher;
    private Instant lastPrune = Instant.EPOCH;

    public NotificationJob(NotificationDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Scheduled(fixedDelayString = "${ift.notify.interval:5s}", initialDelayString = "${ift.notify.initial-delay:20s}")
    public void run() {
        try {
            for (int round = 0; round < 20; round++) {
                if (dispatcher.dispatch(500) < 500) {
                    break;
                }
            }
            if (Duration.between(lastPrune, Instant.now()).toHours() >= 1) {
                lastPrune = Instant.now();
                int deleted = dispatcher.prune();
                if (deleted > 0) {
                    log.info("Alerts: {} deleted after their keeping time", deleted);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Alert dispatch failed; the queue stays and is taken on the next run", e);
        }
    }
}
