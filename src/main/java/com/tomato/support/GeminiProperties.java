package com.tomato.support;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Gemini settings (tomato.support.gemini.*). With a blank api-key the AI is off and every
 * answer comes from the rule-based templates.
 */
@ConfigurationProperties(prefix = "tomato.support.gemini")
public record GeminiProperties(
        String apiKey,
        String model,
        String baseUrl,
        Duration timeout,
        int maxToolRounds) {

    public boolean enabled() {
        return apiKey != null && !apiKey.isBlank();
    }
}
