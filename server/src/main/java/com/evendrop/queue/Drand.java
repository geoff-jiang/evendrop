package com.evendrop.queue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import com.evendrop.EvendropProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads public random numbers from drand's quicknet, which publishes a new one every 3 seconds. */
@Component
public class Drand {

    public static final String CHAIN = "52db9ba70e0cc0f6eaf7803dd07447a1f5477735fd3f661792ba94600c84e971";
    static final long GENESIS = 1_692_803_367;
    static final long PERIOD = 3;

    private static final Logger log = LoggerFactory.getLogger(Drand.class);

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final List<URI> urls;
    private final JsonMapper json;

    Drand(EvendropProperties properties, JsonMapper json) {
        this.urls = properties.waitingRoom().drandUrls();
        this.json = json;
    }

    /** The first round published at or after this moment. */
    public static long roundAt(Instant time) {
        long milliseconds = time.toEpochMilli() - GENESIS * 1000;
        return Math.ceilDiv(milliseconds, PERIOD * 1000) + 1;
    }

    public static Instant timeOf(long round) {
        return Instant.ofEpochSecond(GENESIS + (round - 1) * PERIOD);
    }

    /** The random number of a round as hex, or empty if no server has it yet. */
    public Optional<String> randomness(long round) {
        for (URI url : urls) {
            try {
                var request = HttpRequest.newBuilder(url.resolve("/" + CHAIN + "/public/" + round))
                        .timeout(Duration.ofSeconds(3)).build();
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    return Optional.of(read(response.body(), round));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (Exception e) {
                log.warn("No round {} from {}: {}", round, url, e.toString());
            }
        }
        return Optional.empty();
    }

    /** The number must be the hash of the round's signature. We trust drand's servers for the signature itself. */
    String read(String body, long round) {
        JsonNode answer = json.readTree(body);
        String randomness = answer.path("randomness").asString();
        String expected = Draw.fingerprint(HexFormat.of().parseHex(answer.path("signature").asString()));
        if (answer.path("round").asLong() != round || !randomness.equals(expected)) {
            throw new IllegalStateException("drand answer does not add up");
        }
        return randomness;
    }
}
