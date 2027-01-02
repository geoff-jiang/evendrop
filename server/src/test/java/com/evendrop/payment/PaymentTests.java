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
import com.evendrop.drop.DropRepository;
import com.evendrop.fake.FakeStripe;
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
import org.springframework.http.HttpStatusCode;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

@Import(TestServices.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "evendrop.worker.enabled=true")
class PaymentTests {

    private static final Duration LONG = Duration.ofMinutes(5);

    /** One buyer with a hold and a payment that is ready to approve. */
    private record Checkout(UUID holdId, String intentId, long deadline) {
    }

    @LocalServerPort int port;
    @Autowired DropRepository drops;
    @Autowired HoldRepository holds;
    @Autowired PaymentRepository payments;
    @Autowired PaymentProcessor processor;
    @Autowired TestAccounts accounts;
    @Autowired FakeStripe stripe;
    @Autowired JdbcClient jdbc;

    private RestClient app;
    private RestClient stripeSite;

    @BeforeEach
    void connect() {
        stripe.sendWebhooksTo(URI.create("http://localhost:" + port + "/api/stripe/events"));
        stripe.deliveries = 1;
        app = clientFor(port);
        stripeSite = clientFor(stripe.port());
    }

    @AfterEach
    void dataIsConsistent() throws IOException {
        String check = Files.readString(Path.of("../checks/invariants.sql"));
        assertThat(jdbc.sql(check).query().listOfRows()).isEmpty();
    }

    @Test
    void payingSellsTheTicket() {
        UUID drop = drops.create("one sale", 1);
        Checkout buyer = checkout(drop, LONG);

        approve(buyer, "pm_card_visa");

        await().until(() -> drops.find(drop).orElseThrow().sold() == 1);
        assertThat(stripe.chargesFor(buyer.intentId())).isEqualTo(1);
    }

    @Test
    void everyEventArrivingThreeTimesStillChargesOnce() throws Exception {
        UUID drop = drops.create("repeats", 100);
        List<Checkout> buyers = checkouts(drop, 100, LONG);
        stripe.deliveries = 3;

        allAtOnce(buyers, buyer -> approve(buyer, "pm_card_visa"));

        await().atMost(Duration.ofSeconds(30)).until(() -> drops.find(drop).orElseThrow().sold() == 100);
        queueIsQuiet();
        assertThat(buyers).allSatisfy(b -> assertThat(stripe.chargesFor(b.intentId())).isEqualTo(1));
    }

    @Test
    void paymentsAroundTheDeadlineEitherSellOrReleaseTheMoney() throws Exception {
        UUID drop = drops.create("deadline", 1_000);
        // All holds end together. Approvals land from 1.5 seconds before that to 0.5 seconds after.
        List<Checkout> buyers = checkouts(drop, 1_000, Duration.ofSeconds(8));

        allAtOnce(buyers, buyer -> {
            long offset = buyers.indexOf(buyer) * 2L - 1_500;
            Thread.sleep(Math.max(0, buyer.deadline() + offset - System.currentTimeMillis()));
            approve(buyer, "pm_card_visa");
        });

        await().atMost(Duration.ofSeconds(60)).until(() -> drops.find(drop).orElseThrow().held() == 0);
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(buyers)
                .allSatisfy(b -> assertThat(stripe.statusOf(b.intentId())).isIn("succeeded", "canceled")));
        assertThat(buyers).allSatisfy(b -> {
            boolean paid = payments.status(b.intentId()).orElseThrow().equals("paid");
            assertThat(stripe.chargesFor(b.intentId())).isEqualTo(paid ? 1 : 0);
        });
        assertThat(drops.find(drop).orElseThrow().sold())
                .as("the race must go both ways to prove anything").isBetween(1, 999);
    }

    @Test
    void aLostReplyDoesNotChargeTwice() {
        UUID drop = drops.create("lost reply", 1);
        Checkout buyer = checkout(drop, LONG);

        approve(buyer, "pm_fake_reply_lost");

        await().atMost(Duration.ofSeconds(40)).until(() -> drops.find(drop).orElseThrow().sold() == 1);
        assertThat(stripe.chargesFor(buyer.intentId())).isEqualTo(1);
    }

    @Test
    void aRefusedCapturePutsTheTicketBack() {
        UUID drop = drops.create("refused", 1);
        Checkout buyer = checkout(drop, LONG);

        approve(buyer, "pm_fake_refused");

        await().until(() -> payments.status(buyer.intentId()).orElseThrow().equals("failed"));
        assertThat(drops.find(drop).orElseThrow().available()).isEqualTo(1);
        assertThat(stripe.chargesFor(buyer.intentId())).isZero();
    }

    @Test
    void aWorkerThatDiesMidPaymentLeavesTheTicketSafe() throws Exception {
        UUID drop = drops.create("crash", 1);
        Checkout buyer = checkout(drop, Duration.ofSeconds(1));
        stripe.deliveries = 0; // the first worker already took the event
        approve(buyer, "pm_card_visa");
        payments.startCapture(buyer.intentId()); // ...got this far, and died

        Thread.sleep(3_000); // well past the deadline, and the expiry job has run
        assertThat(drops.find(drop).orElseThrow().held()).isEqualTo(1);

        processor.process(new PaymentMessage(buyer.intentId(), true)); // the queue delivers it again
        assertThat(drops.find(drop).orElseThrow().sold()).isEqualTo(1);
        assertThat(stripe.chargesFor(buyer.intentId())).isEqualTo(1);
    }

    @Test
    void askingToPayTwiceGivesTheSamePayment() {
        UUID drop = drops.create("double click", 1);
        UUID account = UUID.randomUUID();
        UUID hold = hold(drop, account, LONG).holdId();

        assertThat(startPayment(hold, account)).isEqualTo(startPayment(hold, account));
    }

    @Test
    void onlyTheOwnerCanPay() {
        UUID drop = drops.create("not yours", 1);
        UUID hold = hold(drop, UUID.randomUUID(), LONG).holdId();

        HttpStatusCode status = app.post().uri("/api/holds/{id}/payment", hold)
                .header("Cookie", accounts.cookie(UUID.randomUUID()))
                .exchange((request, response) -> response.getStatusCode());

        assertThat(status.value()).isEqualTo(409);
    }

    @Test
    void aForgedEventIsRejected() {
        String body = "{\"type\":\"payment_intent.amount_capturable_updated\"}";

        HttpStatusCode status = app.post().uri("/api/stripe/events")
                .header("Stripe-Signature", FakeStripe.sign(body, "wrong secret"))
                .body(body)
                .exchange((request, response) -> response.getStatusCode());

        assertThat(status.value()).isEqualTo(400);
    }

    private interface Step {
        void run(Checkout buyer) throws Exception;
    }

    private List<Checkout> checkouts(UUID drop, int count, Duration holdFor) throws Exception {
        List<Callable<Checkout>> work = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            work.add(() -> checkout(drop, holdFor));
        }
        return results(work);
    }

    private Checkout checkout(UUID drop, Duration holdFor) {
        UUID account = UUID.randomUUID();
        Held held = hold(drop, account, holdFor);
        return new Checkout(held.holdId(), startPayment(held.holdId(), account).intentId(),
                held.expiresAt().toEpochMilli());
    }

    private Held hold(UUID drop, UUID account, Duration holdFor) {
        return (Held) await().until(() -> holds.tryClaim(drop, account, 1, holdFor), java.util.Optional::isPresent)
                .orElseThrow();
    }

    private PaymentGateway.Payment startPayment(UUID hold, UUID account) {
        return app.post().uri("/api/holds/{id}/payment", hold)
                .header("Cookie", accounts.cookie(account))
                .retrieve().body(PaymentGateway.Payment.class);
    }

    /** What the buyer's browser does. The answer may be an error if the payment was already closed. */
    private void approve(Checkout buyer, String paymentMethod) {
        stripeSite.post().uri("/v1/payment_intents/{id}/confirm", buyer.intentId())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .body("payment_method=" + paymentMethod)
                .exchange((request, response) -> response.getStatusCode());
    }

    /** Gives leftover copies of events time to arrive. */
    private static void queueIsQuiet() throws InterruptedException {
        Thread.sleep(2_000);
    }

    private static void allAtOnce(List<Checkout> buyers, Step step) throws Exception {
        List<Callable<Void>> work = new ArrayList<>();
        for (Checkout buyer : buyers) {
            work.add(() -> {
                step.run(buyer);
                return null;
            });
        }
        results(work);
    }

    private static <T> List<T> results(List<Callable<T>> work) throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<T> results = new ArrayList<>();
            for (Future<T> future : pool.invokeAll(work)) {
                results.add(future.get());
            }
            return results;
        }
    }

    private static RestClient clientFor(int port) {
        return RestClient.create("http://localhost:" + port);
    }
}
