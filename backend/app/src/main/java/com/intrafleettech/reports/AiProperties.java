package com.intrafleettech.reports;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * The optional AI summary of a report ({@code ift.ai.*}). Without an API key the feature does not exist: nothing
 * is sent anywhere and the endpoints say it is unavailable.
 *
 * @param apiKey          Claude API key of the Intrafleettech account (IFT_AI_API_KEY)
 * @param model           model id; the default is Anthropic's current Opus
 * @param effort          low, medium, high, xhigh or max: how much the model reasons before answering
 * @param fallbacks       let the provider answer with another model when the first one declines a request
 * @param sendDriverNames false (the default): drivers are sent as "Driver 1", "Driver 2", ... and the names are
 *                        put back into the answer here, so no driver's name leaves the server
 * @param dailyLimit      new summaries a client may ask for in 24 hours; repeats of a stored answer are free
 * @param baseUrl         only for tests: another address for the API
 */
@ConfigurationProperties(prefix = "ift.ai")
public record AiProperties(String apiKey, String model, String effort, Boolean fallbacks, Boolean sendDriverNames,
                           Integer dailyLimit, Integer maxTokens, Duration timeout, String baseUrl) {

    public AiProperties {
        apiKey = apiKey == null ? "" : apiKey.trim();
        model = model == null || model.isBlank() ? "claude-opus-5-5" : model.trim();
        effort = effort == null || effort.isBlank() ? "medium" : effort.trim().toLowerCase();
        fallbacks = fallbacks == null || fallbacks;
        sendDriverNames = sendDriverNames != null && sendDriverNames;
        dailyLimit = dailyLimit == null || dailyLimit < 1 ? 50 : dailyLimit;
        maxTokens = maxTokens == null || maxTokens < 1_024 ? 16_000 : maxTokens;
        timeout = timeout == null ? Duration.ofMinutes(3) : timeout;
        baseUrl = baseUrl == null || baseUrl.isBlank() ? null : baseUrl.trim();
    }

    public boolean configured() {
        return !apiKey.isEmpty();
    }
}
