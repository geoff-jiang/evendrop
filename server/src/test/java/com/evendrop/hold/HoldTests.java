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

import com.evendrop.TestServices;
import com.evendrop.drop.DropRepository;
import com.evendrop.hold.ClaimResult.Held;
import com.evendrop.hold.ClaimResult.NoSuchDrop;
import com.evendrop.hold.ClaimResult.NotEnough;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@Import(TestServices.class)
@SpringBootTest(properties = "spring.datasource.hikari.maximum-pool-size=50")
class HoldTests {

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
        holds.tryClaim(drop, account, 1, Duration.ofMillis(200));

        await().atMost(Duration.ofSeconds(10))
                .until(() -> holds.countAvailable(drop).orElseThrow() == 1);

        assertThat(service.claim(drop, UUID.randomUUID(), 1)).isInstanceOf(Held.class);
    }

    @Test
    void claimingFromAMissingDropSaysSo() {
        assertThat(service.claim(UUID.randomUUID(), UUID.randomUUID(), 1)).isInstanceOf(NoSuchDrop.class);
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
}
