package com.evendrop;

import java.net.URI;
import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("evendrop")
public record EvendropProperties(Duration holdDuration, Duration expiryInterval, Stripe stripe, Queue queue,
        WaitingRoom waitingRoom, RateLimit rateLimit) {

    public record Stripe(String apiKey, String apiBase, String webhookSecret, String currency) {
    }

    /** {@code endpoint} is set only when running against something other than AWS. */
    public record Queue(String url, String endpoint) {
    }

    public record WaitingRoom(Duration turnDuration, Duration drawDelay, List<URI> drandUrls) {
    }

    /** All in requests per second. */
    public record RateLimit(double perAccount, double perAddress, double signInPerAddress) {
    }
}
