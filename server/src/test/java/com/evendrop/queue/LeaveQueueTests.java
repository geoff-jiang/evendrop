package com.evendrop.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import com.evendrop.TestAccounts;
import com.evendrop.TestServices;
import com.evendrop.drop.DropRepository;
import com.evendrop.hold.ClaimResult.Held;
import com.evendrop.hold.HoldService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.web.client.RestClient;

/** DELETE /api/drops/{id}/entry gives up your place: 204 if you had one, 409 if you didn't. */
@Import(TestServices.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class LeaveQueueTests {

    @LocalServerPort int port;
    @Autowired DropRepository drops;
    @Autowired EntryRepository entries;
    @Autowired HoldService service;
    @Autowired TestAccounts accounts;

    private UUID drop;
    private UUID first;
    private UUID second;

    /** Two tickets, so one turn at a time. Two people are in line, and the first one's turn is open. */
    @BeforeEach
    void twoPeopleInLine() {
        Instant opensAt = Instant.now();
        drop = drops.create("leaving", 2, opensAt, Drand.roundAt(opensAt));
        first = accounts.create();
        second = accounts.create();
        entries.join(drop, first);
        entries.join(drop, second);
        awaitStatus(first, "open");
    }

    @Test
    void leavingDuringYourTurnPassesItOnAtOnce() {
        assertThat(leave(first)).isEqualTo(204);

        awaitStatus(second, "open"); // without waiting two minutes for the turn to run out
    }

    @Test
    void leavingWhileWaitingGivesUpYourPlace() {
        assertThat(leave(second)).isEqualTo(204);

        assertThat(status(second)).isEqualTo("missed");
        assertThat(leave(second)).as("nothing left to give up").isEqualTo(409);
    }

    @Test
    void youCannotLeaveAfterClaiming() {
        assertThat(service.claim(drop, first, 2)).isInstanceOf(Held.class);

        assertThat(leave(first)).isEqualTo(409);
        assertThat(status(first)).isEqualTo("claimed");
    }

    private void awaitStatus(UUID person, String status) {
        await().atMost(Duration.ofSeconds(15)).until(() -> status(person).equals(status));
    }

    private String status(UUID person) {
        return entries.find(drop, person).orElseThrow().status();
    }

    private int leave(UUID person) {
        return RestClient.create("http://localhost:" + port).delete().uri("/api/drops/{id}/entry", drop)
                .header("Cookie", accounts.cookie(person))
                .exchange((request, response) -> response.getStatusCode().value());
    }
}
