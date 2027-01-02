package com.evendrop.limit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.evendrop.TestAccounts;
import com.evendrop.TestServices;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Import(TestServices.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "evendrop.rate-limit.per-account=10")
class RateLimitTests {

    @LocalServerPort int port;
    @Autowired TestAccounts accounts;

    @Test
    void oneFloodingAccountIsSlowedDownAndNobodyElseIs() throws Exception {
        // The default client waits and tries again when it gets a 429, which would hide the limit.
        RestClient app = RestClient.builder().requestFactory(new JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + port).build();
        String flooder = accounts.cookie(UUID.randomUUID());
        List<Callable<Integer>> flood = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            flood.add(() -> status(app, flooder));
        }

        int allowed = 0;
        long start = System.nanoTime();
        try (var pool = Executors.newFixedThreadPool(50)) {
            for (Future<Integer> answer : pool.invokeAll(flood)) {
                assertThat(answer.get()).isIn(200, 429);
                allowed += answer.get() == 200 ? 1 : 0;
            }
        }
        double seconds = Duration.ofNanos(System.nanoTime() - start).toMillis() / 1000.0;

        // A full bucket of 20, then 10 more each second.
        assertThat(allowed).isBetween(20, (int) Math.ceil(21 + 10 * seconds));
        assertThat(status(app, accounts.cookie(UUID.randomUUID()))).isEqualTo(200);
        Thread.sleep(300);
        assertThat(status(app, flooder)).as("the bucket refills").isEqualTo(200);
    }

    private static int status(RestClient app, String cookie) {
        return app.get().uri("/api/session").header("Cookie", cookie)
                .exchange((request, response) -> {
                    response.getBody().readAllBytes(); // so the connection can be used again
                    return response.getStatusCode().value();
                });
    }
}
