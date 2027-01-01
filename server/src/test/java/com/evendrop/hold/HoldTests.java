package com.evendrop.hold;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.evendrop.drop.DropRepository;
import com.evendrop.hold.ClaimResult.Held;
import com.evendrop.hold.ClaimResult.NoSuchDrop;
import com.evendrop.hold.ClaimResult.NotEnough;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = "spring.datasource.hikari.maximum-pool-size=50")
class HoldTests {

    @TestConfiguration
    static class Database {
        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer("postgres:18-alpine");
        }
    }

    private static final Duration LONG = Duration.ofMinutes(5);

    @Autowired DropRepository drops;
    @Autowired HoldService service;
    @Autowired HoldRepository holds;
    @Autowired JdbcClient jdbc;

    @AfterEach
    void dataIsConsistent() throws IOException {
        String check = Files.readString(Path.of("../checks/invariants.sql"));
        assertThat(jdbc.sql(check).query().listOfRows()).isEmpty();
    }

    @RepeatedTest(5)
    void fiveThousandClaimsHoldExactlyTwoHundredTickets() throws Exception {
        UUID drop = drops.create("rush", 200);

        List<ClaimResult> results = allAtOnce(5_000, () -> service.claim(drop, UUID.randomUUID(), 1));

        List<Integer> numbers = results.stream()
                .filter(Held.class::isInstance)
                .flatMap(r -> ((Held) r).ticketNumbers().stream())
                .toList();
        assertThat(numbers).hasSize(200).doesNotHaveDuplicates();
        assertThat(results).filteredOn(r -> !(r instanceof Held)).allMatch(NotEnough.class::isInstance);
    }

    @Test
    void pairsAndSinglesTogetherNeverExceedTheTotal() throws Exception {
        UUID drop = drops.create("mixed", 201);

        List<ClaimResult> results = allAtOnce(2_000,
                () -> service.claim(drop, UUID.randomUUID(), Math.random() < 0.5 ? 1 : 2));

        List<Integer> numbers = results.stream()
                .filter(Held.class::isInstance)
                .flatMap(r -> ((Held) r).ticketNumbers().stream())
                .toList();
        assertThat(numbers).doesNotHaveDuplicates();
        assertThat(numbers.size() + holds.countAvailable(drop).orElseThrow()).isEqualTo(201);
    }

    @Test
    void aPairIsAllOrNothing() {
        UUID drop = drops.create("one left", 1);

        assertThat(service.claim(drop, UUID.randomUUID(), 2)).isEqualTo(new NotEnough(1));
        assertThat(service.claim(drop, UUID.randomUUID(), 1)).isInstanceOf(Held.class);
    }

    @Test
    void anUnpaidHoldGoesBackOnSale() {
        UUID drop = drops.create("expiry", 1);
        UUID account = UUID.randomUUID();
        Held held = hold(drop, account, Duration.ofMillis(200));

        await().atMost(Duration.ofSeconds(10))
                .until(() -> holds.countAvailable(drop).orElseThrow() == 1);

        assertThat(holds.confirm(held.holdId(), account)).isFalse();
        assertThat(service.claim(drop, UUID.randomUUID(), 1)).isInstanceOf(Held.class);
    }

    @Test
    void confirmingAndExpiringAtTheSameMomentHasOneWinner() throws Exception {
        UUID drop = drops.create("race", 200);
        List<UUID> accounts = new ArrayList<>();
        List<Held> all = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            accounts.add(UUID.randomUUID());
            all.add(hold(drop, accounts.get(i), Duration.ofMillis(1_500)));
        }
        // Confirmations land from 100 ms before to 100 ms after each hold's own deadline,
        // while the expiry job runs flat out.
        List<Callable<Boolean>> work = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            Held held = all.get(i);
            UUID account = accounts.get(i);
            long offset = i - 100;
            work.add(() -> {
                long wait = held.expiresAt().toEpochMilli() + offset - System.currentTimeMillis();
                Thread.sleep(Math.max(0, wait));
                holds.expireDue(10);
                return holds.confirm(held.holdId(), account);
            });
        }
        long confirmed;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            confirmed = pool.invokeAll(work).stream().filter(HoldTests::join).count();
        }

        await().atMost(Duration.ofSeconds(10)).until(() -> drops.find(drop).orElseThrow().held() == 0);
        var summary = drops.find(drop).orElseThrow();
        assertThat(summary.sold()).isEqualTo((int) confirmed);
        assertThat(summary.available()).isEqualTo(200 - (int) confirmed);
        assertThat(confirmed).as("the race must go both ways to prove anything").isBetween(1L, 199L);
    }

    @Test
    void someoneElsesHoldCannotBeConfirmed() {
        UUID drop = drops.create("not yours", 1);
        Held held = hold(drop, UUID.randomUUID(), LONG);

        assertThat(holds.confirm(held.holdId(), UUID.randomUUID())).isFalse();
    }

    @Test
    void claimingFromAMissingDropSaysSo() {
        assertThat(service.claim(UUID.randomUUID(), UUID.randomUUID(), 1)).isInstanceOf(NoSuchDrop.class);
    }

    private Held hold(UUID drop, UUID account, Duration duration) {
        return (Held) holds.tryClaim(drop, account, 1, duration).orElseThrow();
    }

    private static <T> List<T> allAtOnce(int count, Callable<T> task) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }

    private static boolean join(Future<Boolean> future) {
        return future.resultNow();
    }
}
