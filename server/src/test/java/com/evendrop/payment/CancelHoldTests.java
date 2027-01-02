package com.evendrop.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.evendrop.TestAccounts;
import com.evendrop.TestServices;
import com.evendrop.fake.FakeStripe;
import com.evendrop.drop.DropRepository;
import com.evendrop.hold.ClaimResult.Held;
import com.evendrop.hold.HoldRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/** DELETE /api/holds/{id} gives the tickets back early: 204 if it did, 409 if there was nothing to give back. */
@Import(TestServices.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "evendrop.worker.enabled=true")
class CancelHoldTests {

    private record Buyer(UUID account, UUID hold) {
    }

    @LocalServerPort int port;
    @Autowired DropRepository drops;
    @Autowired HoldRepository holds;
    @Autowired TestAccounts accounts;
    @Autowired FakeStripe stripe;
    @Autowired JdbcClient jdbc;

    private RestClient app;

    @BeforeEach
    void connect() {
        app = RestClient.create("http://localhost:" + port);
        stripe.sendWebhooksTo(URI.create("http://localhost:" + port + "/api/stripe/events"));
        stripe.deliveries = 1;
    }

    @AfterEach
    void dataIsConsistent() throws IOException {
        String check = Files.readString(Path.of("../checks/invariants.sql"));
        assertThat(jdbc.sql(check).query().listOfRows()).isEmpty();
    }

    @Test
    void cancellingPutsTheTicketBack() {
        UUID drop = drops.create("changed my mind", 1);
        Buyer buyer = buyer(drop);

        assertThat(cancel(buyer.hold(), buyer.account())).isEqualTo(204);

        assertThat(drops.find(drop).orElseThrow().available()).isEqualTo(1);
        assertThat(cancel(buyer.hold(), buyer.account())).as("nothing left to cancel").isEqualTo(409);
    }

    @Test
    void onlyTheOwnerCanCancel() {
        UUID drop = drops.create("not yours", 1);
        Buyer buyer = buyer(drop);

        assertThat(cancel(buyer.hold(), UUID.randomUUID())).isEqualTo(409);

        assertThat(drops.find(drop).orElseThrow().held()).isEqualTo(1);
    }

    @Test
    void cancellingClosesAPaymentThatWasStarted() {
        Buyer buyer = buyer(drops.create("half paid", 1));
        String intent = startPayment(buyer);

        assertThat(cancel(buyer.hold(), buyer.account())).isEqualTo(204);

        await().until(() -> stripe.statusOf(intent).equals("canceled"));
    }

    @Test
    void cancellingAndPayingAtTheSameMomentHasOneWinner() throws Exception {
        int count = 200;
        UUID drop = drops.create("cancel or pay", count);
        List<Buyer> buyers = new ArrayList<>();
        List<String> intents = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            buyers.add(buyer(drop));
            intents.add(startPayment(buyers.get(i)));
        }

        // Every buyer approves the payment, then cancels 0 to 199 milliseconds later.
        List<Callable<Integer>> work = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int n = i;
            work.add(() -> {
                approve(intents.get(n));
                Thread.sleep(n);
                return cancel(buyers.get(n).hold(), buyers.get(n).account());
            });
        }
        List<Integer> answers = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(50)) {
            for (Future<Integer> answer : pool.invokeAll(work)) {
                answers.add(answer.get());
            }
        }

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(intents)
                .allSatisfy(intent -> assertThat(stripe.statusOf(intent)).isIn("succeeded", "canceled")));
        await().until(() -> drops.find(drop).orElseThrow().held() == 0);
        for (int i = 0; i < count; i++) {
            assertThat(stripe.chargesFor(intents.get(i)))
                    .as("charges after cancelling answered " + answers.get(i))
                    .isEqualTo(answers.get(i) == 204 ? 0 : 1);
        }
        assertThat(answers).as("both must win sometimes to prove anything").contains(204, 409);
    }

    private Buyer buyer(UUID drop) {
        UUID account = UUID.randomUUID();
        Held held = (Held) holds.tryClaim(drop, account, 1, Duration.ofMinutes(5)).orElseThrow();
        return new Buyer(account, held.holdId());
    }

    private String startPayment(Buyer buyer) {
        return app.post().uri("/api/holds/{id}/payment", buyer.hold())
                .header("Cookie", accounts.cookie(buyer.account()))
                .retrieve().body(PaymentGateway.Payment.class).intentId();
    }

    private void approve(String intentId) {
        RestClient.create("http://localhost:" + stripe.port())
                .post().uri("/v1/payment_intents/{id}/confirm", intentId)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .body("payment_method=pm_card_visa")
                .retrieve().toBodilessEntity();
    }

    private int cancel(UUID hold, UUID account) {
        return app.delete().uri("/api/holds/{id}", hold)
                .header("Cookie", accounts.cookie(account))
                .exchange((request, response) -> response.getStatusCode().value());
    }
}
