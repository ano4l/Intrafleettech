package com.intrafleettech.platform;

import com.intrafleettech.ops.AlertService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Intrafleettech staff: the platform's own health and alerts (progress.md P6-4). Counts and durations only; no
 * client's data.
 */
@RestController
@RequestMapping("/api/v1/platform/ops")
@PreAuthorize("hasRole('PLATFORM_ADMIN')")
public class PlatformOpsController {

    public record TestResult(boolean channelConfigured, boolean delivered) {
    }

    private final AlertService alerts;

    public PlatformOpsController(AlertService alerts) {
        this.alerts = alerts;
    }

    /** What was measured at the last evaluation (at most 90 seconds ago), and every alert with its state. */
    @GetMapping("/status")
    public AlertService.Status status() {
        return alerts.status();
    }

    /** Sends a test message through the alert channel: the way to find out that it works before it is needed. */
    @PostMapping("/test-alert")
    public TestResult testAlert() {
        boolean configured = alerts.status().channelConfigured();
        // Without a channel the message only reaches the log, which is not what the caller is asking about.
        return new TestResult(configured, alerts.sendTest() && configured);
    }
}
