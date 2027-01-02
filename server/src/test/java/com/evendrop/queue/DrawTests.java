package com.evendrop.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.stream.IntStream;

import com.evendrop.EvendropProperties;
import com.evendrop.EvendropProperties.WaitingRoom;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class DrawTests {

    private static final String REAL_ROUND = """
            {"round":1000,"randomness":"fe290beca10872ef2fb164d2aa4442de4566183ec51c56ff3cd603d930e54fdd",\
            "signature":"b44679b9a59af2ec876b1a6b1ad52ea9b1615fc3982b19576350f93447cb1125e342b73a8dd2bacbe47e4b6b63ed5e39"}""";

    private final Drand drand = new Drand(new EvendropProperties(null, null, null, null,
            new WaitingRoom(Duration.ofMinutes(2), Duration.ZERO, List.of(URI.create("http://localhost"))), null),
            new JsonMapper());

    /** 1,000 draws of 10,000 people. The first 100 places win, and every tenth of the line should win equally often. */
    @Test
    void joiningEarlierDoesNotHelp() {
        List<UUID> inJoinOrder = IntStream.range(0, 10_000).mapToObj(i -> new UUID(i * 7_919L, i)).toList();
        Map<UUID, Integer> joined = new HashMap<>();
        inJoinOrder.forEach(id -> joined.put(id, joined.size()));
        AtomicLongArray wins = new AtomicLongArray(10);

        IntStream.range(0, 1_000).parallel().forEach(draw -> {
            byte[] seed = ByteBuffer.allocate(32).putInt(draw).array();
            Draw.order(seed, "%064x".formatted(draw), inJoinOrder).stream().limit(100)
                    .forEach(id -> wins.incrementAndGet(joined.get(id) / 1_000));
        });

        double expected = 10_000;
        double chiSquare = IntStream.range(0, 10).mapToDouble(i -> Math.pow(wins.get(i) - expected, 2) / expected).sum();
        System.out.printf("Wins by tenth of the line: %s, chi-square %.2f%n", wins, chiSquare);
        assertThat(chiSquare).as("above 21.67 would happen by chance 1 time in 100").isLessThan(21.67);
    }

    @Test
    void theSeedAndTheRandomNumberBothChangeTheOrder() {
        List<UUID> entries = IntStream.range(0, 50).mapToObj(i -> new UUID(0, i)).toList();
        List<UUID> order = Draw.order(new byte[32], "00", entries);

        assertThat(Draw.order(new byte[32], "00", entries.reversed())).isEqualTo(order);
        assertThat(Draw.order(new byte[32], "01", entries)).isNotEqualTo(order);
        assertThat(Draw.order(new byte[] {1}, "00", entries)).isNotEqualTo(order);
    }

    @Test
    void readsARealDrandRound() {
        assertThat(drand.read(REAL_ROUND, 1000)).startsWith("fe290bec");
        assertThatThrownBy(() -> drand.read(REAL_ROUND, 1001)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> drand.read(REAL_ROUND.replace("fe290", "0e290"), 1000))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theNamedRoundIsNeverPublishedBeforeTheGivenTime() {
        Instant onTheDot = Instant.ofEpochSecond(Drand.GENESIS + 30);
        assertThat(Drand.timeOf(Drand.roundAt(onTheDot))).isEqualTo(onTheDot);
        assertThat(Drand.timeOf(Drand.roundAt(onTheDot.plusMillis(1)))).isEqualTo(onTheDot.plusSeconds(3));
    }
}
