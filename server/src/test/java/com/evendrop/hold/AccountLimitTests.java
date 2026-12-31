package com.evendrop.hold;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import com.evendrop.drop.DropRepository;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** An account may have at most two tickets per drop, counting both held and sold. */
@SpringBootTest(properties = "spring.datasource.hikari.maximum-pool-size=50")
class AccountLimitTests {

    @TestConfiguration
    static class Database {
        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer("postgres:18-alpine");
        }
    }

    @Autowired DropRepository drops;
    @Autowired HoldService service;

    @Test
    void aThirdTicketIsRefused() {
        UUID drop = drops.create("one at a time", 10);
        UUID account = UUID.randomUUID();

        service.claim(drop, account, 1);
        service.claim(drop, account, 1);
        service.claim(drop, account, 1);

        assertThat(drops.find(drop).orElseThrow().held()).isEqualTo(2);
    }

    @RepeatedTest(5)
    void fiftyClaimsAtOnceStillGetOnlyTwoTickets() throws Exception {
        UUID drop = drops.create("all at once", 100);
        UUID account = UUID.randomUUID();
        List<Callable<ClaimResult>> claims = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            claims.add(() -> service.claim(drop, account, 1));
        }
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            pool.invokeAll(claims);
        }

        assertThat(drops.find(drop).orElseThrow().held()).isEqualTo(2);
    }

    @Test
    void theLimitIsPerDropAndPerAccount() {
        UUID first = drops.create("first", 10);
        UUID second = drops.create("second", 10);
        UUID account = UUID.randomUUID();

        service.claim(first, account, 2);
        service.claim(second, account, 2);
        service.claim(first, UUID.randomUUID(), 2);

        assertThat(drops.find(first).orElseThrow().held()).isEqualTo(4);
        assertThat(drops.find(second).orElseThrow().held()).isEqualTo(2);
    }
}
