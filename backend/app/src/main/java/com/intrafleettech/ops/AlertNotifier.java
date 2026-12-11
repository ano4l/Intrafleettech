package com.intrafleettech.ops;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * Sends an alert to the one configured channel (progress.md P6-4). A message holds the alert's title and its
 * numbers: never a client's name, a vehicle, a driver or a position.
 *
 * <p>Two formats cover the common receivers without a mail server: {@code ntfy} (a push to a phone through an ntfy
 * server) and {@code json} (a Slack-style incoming webhook, which most chat tools accept).
 */
@Component
public class AlertNotifier {

    private static final Logger log = LoggerFactory.getLogger(AlertNotifier.class);

    private final AlertProperties settings;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public AlertNotifier(AlertProperties settings, ObjectMapper json) {
        this.settings = settings;
        this.json = json;
    }

    public boolean configured() {
        return settings.webhookUrl() != null;
    }

    /**
     * @return whether the message is out of our hands. With no channel configured it is written to the log, which
     *         counts: there is nowhere else to retry to.
     */
    public boolean send(boolean firing, String title, String detail) {
        String subject = "[" + settings.environment() + "] Intrafleettech" + (firing ? ": " : " resolved: ") + title;
        if (!configured()) {
            log.warn("ALERT {} | {} (no alert channel is configured: set IFT_ALERT_WEBHOOK_URL)", subject, detail);
            return true;
        }
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(settings.webhookUrl()))
                    .timeout(Duration.ofSeconds(15));
            if (settings.webhookToken() != null) {
                request.header("Authorization", "Bearer " + settings.webhookToken());
            }
            if (settings.webhookFormat().equals("json")) {
                request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(
                        json.writeValueAsString(Map.of("text", subject + "\n" + detail)), StandardCharsets.UTF_8));
            } else {
                request.header("Content-Type", "text/plain; charset=utf-8")
                        .header("Title", ascii(subject))
                        .header("Priority", firing ? "high" : "default")
                        .header("Tags", firing ? "rotating_light" : "white_check_mark")
                        .POST(HttpRequest.BodyPublishers.ofString(detail, StandardCharsets.UTF_8));
            }
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 == 2) {
                log.info("Alert sent: {}", subject);
                return true;
            }
            log.error("ALERT NOT DELIVERED (the channel answered {}): {} | {}", response.statusCode(), subject, detail);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.error("ALERT NOT DELIVERED ({}): {} | {}", e.toString(), subject, detail);
        }
        return false;
    }

    /** Header values must be plain ASCII. */
    private static String ascii(String text) {
        return text.replaceAll("[^\\x20-\\x7E]", "?");
    }
}
