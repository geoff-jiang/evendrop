package com.evendrop;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("evendrop")
public record EvendropProperties(Duration holdDuration, Duration expiryInterval, Stripe stripe, Queue queue) {

    public record Stripe(String apiKey, String apiBase, String webhookSecret, String currency) {
    }

    /** {@code endpoint} is set only when running against something other than AWS. */
    public record Queue(String url, String endpoint) {
    }
}
