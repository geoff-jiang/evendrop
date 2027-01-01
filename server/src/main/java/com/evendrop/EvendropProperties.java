package com.evendrop;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("evendrop")
public record EvendropProperties(Duration holdDuration, Duration expiryInterval) {
}
