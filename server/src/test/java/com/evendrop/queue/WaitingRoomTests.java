package com.evendrop.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import com.evendrop.TestAccounts;
import com.evendrop.TestServices;
import com.evendrop.drop.DropRepository;
import com.evendrop.fake.FakeDrand;
import com.evendrop.hold.ClaimResult;
import com.evendrop.hold.ClaimResult.Held;
import com.evendrop.hold.ClaimResult.NotYourTurn;
import com.evendrop.hold.HoldRepository;
import com.evendrop.hold.HoldService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;

@Import(TestServices.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "evendrop.waiting-room.turn-duration=4s")
class WaitingRoomTests {

    private record EntryView(UUID entryId, String status, Long position, Integer maxTickets) {
    }

    private record DrawView(String seedHash, long drandRound, List<UUID> entries, String drandRandomness, List<UUID> order,
            String seed) {
    }

    @LocalServerPort int port;
    @Autowired DropRepository drops;
    @Autowired EntryRepository entries;
    @Autowired HoldService service;
    @Autowired HoldRepository holds;
    @Autowired TestAccounts accounts;
    @Autowired FakeDrand drand;
    @Autowired StringRedisTemplate redis;
    @Autowired @Qualifier("redis") GenericContainer<?> redisServer;
    @Autowired JdbcClient jdbc;

    private RestClient app;

    @BeforeEach
    void connect() {
        app = RestClient.create("http://localhost:" + port);
    }

    @AfterEach
    void dataIsConsistent() throws IOException {
        assertThat(problems()).isEmpty();
    }

    @Test
    void anyoneCanRepeatTheDraw() {
        UUID organizer = accounts.create();
        UUID drop = app.post().uri("/api/drops").header("Cookie", accounts.cookie(organizer))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", "fair", "ticketCount", 10, "opensAt", Instant.now().plusSeconds(3).toString()))
                .retrieve().body(DropRepository.DropSummary.class).id();
        people(40).forEach(person -> entries.join(drop, person));
        DrawView before = draw(drop);
        assertThat(before.entries()).as("still open for entries").isNull();

        waitForDraw(drop);
        assertThat(draw(drop).seed()).as("secret until revealed").isNull();
        assertThat(status(app.post().uri("/api/drops/{id}/draw/reveal", drop)
                .header("Cookie", accounts.cookie(accounts.create())))).as("not the organizer").isEqualTo(409);
        app.post().uri("/api/drops/{id}/draw/reveal", drop).header("Cookie", accounts.cookie(organizer))
                .retrieve().toBodilessEntity();

        DrawView after = draw(drop);
        byte[] seed = HexFormat.of().parseHex(after.seed());
        assertThat(after.drandRound()).isEqualTo(before.drandRound());
        assertThat(Draw.fingerprint(seed)).isEqualTo(before.seedHash());
        assertThat(after.entries()).hasSize(40);
        assertThat(Draw.order(seed, after.drandRandomness(), after.entries()))
                .isEqualTo(after.order())
                .isNotEqualTo(after.entries());
    }

    @Test
    void lateArrivalsQueueBehindTheDrawInOrder() {
        UUID drop = drop(1, 2);
        people(20).forEach(person -> entries.join(drop, person));
        waitForOpening(drop);
        List<UUID> late = people(3);
        late.forEach(person -> entries.join(drop, person));
        waitForDraw(drop);

        // One of the 20 has the only turn, so 19 are still ahead of the first late arrival.
        awaitStatus(drop, atPlace(drop, 1), "open");
        for (int i = 0; i < 3; i++) {
            assertThat(entry(drop, late.get(i)).position()).isEqualTo(20 + i);
        }
    }

    @Test
    void onlyTheEntryWhoseTurnItIsCanClaim() {
        UUID drop = drop(2, 1);
        List<UUID> crowd = people(5);
        crowd.forEach(person -> entries.join(drop, person));
        waitForDraw(drop);
        UUID front = atPlace(drop, 1);
        UUID second = atPlace(drop, 2);
        awaitStatus(drop, front, "open");

        assertThat(service.claim(drop, second, 1)).isInstanceOf(NotYourTurn.class);
        assertThat(service.claim(drop, accounts.create(), 1)).isInstanceOf(NotYourTurn.class);
        assertThat(service.claim(drop, front, 1)).isInstanceOf(Held.class);
        assertThat(service.claim(drop, front, 1)).as("the turn is used up").isInstanceOf(NotYourTurn.class);
    }

    @Test
    void aMissedTurnPassesOnAndRejoinsAtTheBack() {
        UUID drop = drop(2, 1);
        people(3).forEach(person -> entries.join(drop, person));
        waitForDraw(drop);
        UUID front = atPlace(drop, 1);
        UUID second = atPlace(drop, 2);

        awaitStatus(drop, front, "missed");
        awaitStatus(drop, second, "open");
        entries.join(drop, front);

        assertThat(entry(drop, front).status()).isEqualTo("waiting");
        assertThat(entry(drop, front).position()).isEqualTo(2);
        assertThat(atPlace(drop, 1)).as("the result of the draw never changes").isEqualTo(front);
    }

    @Test
    void aSingleTicketIsOfferedOnlyWhenNoOtherCanJoinIt() {
        UUID drop = drop(3, 1);
        people(3).forEach(person -> entries.join(drop, person));
        waitForDraw(drop);
        UUID front = atPlace(drop, 1);
        UUID second = atPlace(drop, 2);
        awaitStatus(drop, front, "open");
        UUID hold = ((Held) service.claim(drop, front, 2)).holdId();

        advance(drop);
        assertThat(entry(drop, second).status()).as("the two held tickets may come back").isEqualTo("waiting");

        holds.cancel(hold, front);
        awaitStatus(drop, second, "open");
        assertThat(entry(drop, second).maxTickets()).isEqualTo(2);
    }

    /** Some people ignore their turn, some take one ticket, and some let their hold go. */
    @Test
    void aWholeSaleNeverPromisesMoreTicketsThanThereAre() throws Exception {
        UUID drop = drop(40, 1);
        List<UUID> crowd = people(200);
        crowd.forEach(person -> entries.join(drop, person));
        waitForDraw(drop);

        try (var servers = Executors.newFixedThreadPool(4)) {
            long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            while (drops.find(drop).orElseThrow().sold() < 40) {
                assertThat(System.nanoTime()).as("the sale is stuck").isLessThan(deadline);
                List<Callable<Object>> work = new ArrayList<>();
                IntStream.range(0, 4).forEach(i -> work.add(() -> advance(drop)));
                for (UUID person : entries.openTurns(drop)) {
                    int kind = Math.floorMod(person.hashCode(), 5);
                    if (kind > 0) {
                        work.add(() -> buy(drop, person, kind));
                    }
                }
                for (Future<Object> done : servers.invokeAll(work)) {
                    done.get();
                }
                assertThat(problems()).isEmpty();
            }
        }
        advance(drop);

        assertThat(crowd).allSatisfy(person -> assertThat(entry(drop, person).status()).isIn("claimed", "sold_out"));
    }

    @Test
    void wipingRedisChangesNobodysPlace() throws Exception {
        UUID drop = drop(1, 1);
        List<UUID> crowd = people(100);
        crowd.forEach(person -> entries.join(drop, person));
        waitForDraw(drop);
        UUID last = atPlace(drop, 100);
        String queue = "queue:" + drop;
        await().until(() -> redis.hasKey(queue));
        long before = entry(drop, last).position();

        redis.execute((RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });

        // A turn may move on meanwhile, so allow for the front of the queue being served.
        assertThat(entry(drop, last).position()).isBetween(before - 1, before);
        await().atMost(Duration.ofSeconds(3)).until(() -> redis.hasKey(queue));
        assertThat(entry(drop, last).position()).isBetween(before - 2, before);
    }

    @Test
    void theQueueKeepsGoingWithoutRedis() {
        UUID drop = drop(1, 1);
        List<UUID> crowd = people(50);
        crowd.forEach(person -> entries.join(drop, person));
        waitForDraw(drop);
        UUID last = atPlace(drop, 50);
        long before = entry(drop, last).position();

        redisServer.getDockerClient().pauseContainerCmd(redisServer.getContainerId()).exec();
        try {
            await().atMost(Duration.ofSeconds(20)).until(() -> entry(drop, last).position() < before);
        } finally {
            redisServer.getDockerClient().unpauseContainerCmd(redisServer.getContainerId()).exec();
        }
    }

    @Test
    void joiningAThousandTimesIsStillOneEntry() throws Exception {
        UUID drop = drop(1, 5);
        UUID eager = accounts.create();
        List<Callable<Object>> work = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            work.add(() -> {
                entries.join(drop, eager);
                return null;
            });
        }
        try (var pool = Executors.newFixedThreadPool(50)) {
            for (Future<Object> done : pool.invokeAll(work)) {
                done.get();
            }
        }

        assertThat(jdbc.sql("select count(*) from entries where drop_id = :drop").param("drop", drop)
                .query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void theDrawWaitsForTheNamedRound() throws Exception {
        drand.down = true;
        try {
            UUID drop = drop(1, 1);
            people(3).forEach(person -> entries.join(drop, person));
            long named = draw(drop).drandRound();
            Thread.sleep(7_000); // the named round and the one after it are both out

            assertThat(draw(drop).drandRandomness()).isNull();
            drand.down = false;
            waitForDraw(drop);
            assertThat(draw(drop).drandRound()).isEqualTo(named);
        } finally {
            drand.down = false;
        }
    }

    private Object buy(UUID drop, UUID person, int kind) {
        ClaimResult result = service.claim(drop, person, kind == 1 ? 1 : 2);
        if (result instanceof Held held) {
            if (kind == 2) {
                holds.cancel(held.holdId(), person);
            } else {
                // What the payment worker does at the end of a payment.
                jdbc.sql("with paid as (update holds set status = 'paid' where id = :id) "
                        + "update tickets set status = 'sold' where hold_id = :id").param("id", held.holdId()).update();
            }
        }
        return result;
    }

    private Object advance(UUID drop) {
        return entries.advance(drop, Duration.ofSeconds(1));
    }

    private List<Map<String, Object>> problems() throws IOException {
        return jdbc.sql(Files.readString(Path.of("../checks/invariants.sql"))).query().listOfRows();
    }

    private List<UUID> people(int count) {
        return IntStream.range(0, count).mapToObj(i -> accounts.create()).toList();
    }

    private UUID drop(int tickets, int opensInSeconds) {
        Instant opensAt = Instant.now().plusSeconds(opensInSeconds);
        return drops.create("waiting room", tickets, opensAt, Drand.roundAt(opensAt));
    }

    private void waitForOpening(UUID drop) {
        await().until(() -> draw(drop).entries() != null);
    }

    private void waitForDraw(UUID drop) {
        await().atMost(Duration.ofSeconds(15)).until(() -> draw(drop).drandRandomness() != null);
    }

    private void awaitStatus(UUID drop, UUID person, String status) {
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(50))
                .until(() -> entry(drop, person).status().equals(status));
    }

    private UUID atPlace(UUID drop, int place) {
        return jdbc.sql("select account_id from entries where drop_id = :drop and draw_place = :place")
                .param("drop", drop).param("place", place)
                .query(UUID.class).single();
    }

    private DrawView draw(UUID drop) {
        return app.get().uri("/api/drops/{id}/draw", drop).retrieve().body(DrawView.class);
    }

    private EntryView entry(UUID drop, UUID person) {
        return app.get().uri("/api/drops/{id}/entry", drop).header("Cookie", accounts.cookie(person))
                .retrieve().body(EntryView.class);
    }

    private static int status(RestClient.RequestHeadersSpec<?> request) {
        return request.exchange((sent, response) -> response.getStatusCode().value());
    }
}
