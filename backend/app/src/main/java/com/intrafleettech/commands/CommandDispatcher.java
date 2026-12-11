package com.intrafleettech.commands;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Sends queued commands as their trackers connect, and expires the ones whose tracker never did. A parked tracker
 * is connected for a few minutes around each report, so this looks often.
 */
@Component
@ConditionalOnProperty(prefix = "ift.commands", name = "dispatch-enabled", havingValue = "true", matchIfMissing = true)
public class CommandDispatcher {

    private static final Logger log = LoggerFactory.getLogger(CommandDispatcher.class);

    private final CommandService commands;

    public CommandDispatcher(CommandService commands) {
        this.commands = commands;
    }

    @Scheduled(fixedDelayString = "${ift.commands.dispatch-interval:5s}", initialDelayString = "${ift.commands.dispatch-initial-delay:PT15S}")
    public void run() {
        try {
            commands.dispatchDue();
        } catch (RuntimeException e) {
            log.error("Command dispatch failed; will retry: {}", e.getMessage());
        }
    }
}
