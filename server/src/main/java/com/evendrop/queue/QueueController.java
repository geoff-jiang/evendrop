package com.evendrop.queue;

import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import com.evendrop.account.SignedIn;
import com.evendrop.queue.EntryRepository.Entry;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/drops/{dropId}")
class QueueController {

    /** {@code position} is known once the draw has happened, {@code turnEndsAt} while it is your turn. */
    record EntryView(UUID entryId, String status, Long position, Integer maxTickets, Instant turnEndsAt) {
    }

    /** Everything needed to repeat the draw. Later fields stay empty until they may be known. */
    record DrawView(Instant opensAt, String seedHash, String drandChain, long drandRound, List<UUID> entries,
            String drandRandomness, List<UUID> order, String seed) {
    }

    private record DrawRow(Instant opensAt, String seedHash, long drandRound, boolean opened, String drandRandomness,
            byte[] seed) {
    }

    private final EntryRepository entries;
    private final LiveQueue live;
    private final JdbcClient jdbc;

    QueueController(EntryRepository entries, LiveQueue live, JdbcClient jdbc) {
        this.entries = entries;
        this.live = live;
        this.jdbc = jdbc;
    }

    /** Safe to send twice: an account that is already in the queue keeps its place. */
    @PostMapping("/entry")
    EntryView join(@PathVariable UUID dropId, @SignedIn UUID accountId) {
        entries.join(dropId, accountId);
        Entry entry = entry(dropId, accountId);
        if (entry.status().equals("waiting") && entry.drawn()) {
            live.add(dropId, accountId, entry.place());
        }
        return view(dropId, entry);
    }

    @GetMapping("/entry")
    EntryView status(@PathVariable UUID dropId, @SignedIn UUID accountId) {
        return view(dropId, entry(dropId, accountId));
    }

    private Entry entry(UUID dropId, UUID accountId) {
        return entries.find(dropId, accountId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private EntryView view(UUID dropId, Entry entry) {
        boolean open = entry.status().equals("open");
        Long position = null;
        if (entry.status().equals("waiting") && entry.drawn()) {
            position = live.position(dropId, entry.accountId())
                    .orElseGet(() -> entries.countAhead(dropId, entry.place()) + 1);
        }
        return new EntryView(entry.id(), entry.status(), position, open ? entry.reserved() : null,
                open ? entry.turnEndsAt() : null);
    }

    @GetMapping("/draw")
    DrawView draw(@PathVariable UUID dropId) {
        DrawRow row = jdbc.sql("""
                select opens_at, seed_hash, drand_round, opens_at <= clock_timestamp() as opened, drand_randomness,
                       case when seed_revealed_at is not null then seed end as seed
                from drops where id = :drop and opens_at is not null
                """)
                .param("drop", dropId)
                .query(DrawRow.class)
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        // Sorted by ID, so the list doesn't give away who joined when.
        List<UUID> early = !row.opened() ? null
                : jdbc.sql("select id from entries where drop_id = :drop and early order by id")
                        .param("drop", dropId).query(UUID.class).list();
        List<UUID> order = row.drandRandomness() == null ? null
                : jdbc.sql("select id from entries where drop_id = :drop and early order by draw_place")
                        .param("drop", dropId).query(UUID.class).list();
        return new DrawView(row.opensAt(), row.seedHash(), Drand.CHAIN, row.drandRound(), early,
                row.drandRandomness(), order, row.seed() == null ? null : HexFormat.of().formatHex(row.seed()));
    }

    /** Publishes the seed, which lets anyone repeat the draw. Only for the organizer, and only after the draw. */
    @PostMapping("/draw/reveal")
    DrawView reveal(@PathVariable UUID dropId, @SignedIn UUID accountId) {
        int revealed = jdbc.sql("""
                update drops set seed_revealed_at = coalesce(seed_revealed_at, clock_timestamp())
                where id = :drop and organizer_id = :account and drawn_at is not null
                """)
                .param("drop", dropId).param("account", accountId)
                .update();
        if (revealed == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        return draw(dropId);
    }
}
