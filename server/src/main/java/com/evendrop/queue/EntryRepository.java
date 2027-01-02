package com.evendrop.queue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Everything about the queue that must never be lost. Each public method is one transaction. */
@Repository
public class EntryRepository {

    /** {@code place} only orders the entries. It means nothing to the buyer until the draw has happened. */
    public record Entry(UUID id, UUID accountId, String status, Long place, int reserved, Instant turnEndsAt,
            boolean drawn) {
    }

    public record DueDraw(UUID dropId, long drandRound) {
    }

    private record Count(int available, int held, int sold, int openTurns, int reserved) {
    }

    private final JdbcClient jdbc;

    EntryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Adds one entry for this account, or none if it has one. After a missed turn, or a claim that came to
     * nothing, joining again puts the entry at the back.
     */
    @Transactional
    public void join(UUID dropId, UUID accountId) {
        int added = jdbc.sql("""
                insert into entries (id, drop_id, account_id, early, place, status)
                select :id, d.id, :account, t.early,
                       case when not t.early then nextval('late_places') end,
                       case when d.sold_out_at is null then 'waiting' else 'sold_out' end
                from drops d, lateral (select clock_timestamp() < d.opens_at as early) t
                where d.id = :drop and d.opens_at is not null
                on conflict (drop_id, account_id) do nothing
                """)
                .param("id", UUID.randomUUID()).param("drop", dropId).param("account", accountId)
                .update();
        if (added == 0) {
            jdbc.sql("""
                    update entries e set status = 'waiting', place = nextval('late_places'), turn_ends_at = null
                    from drops d
                    where d.id = e.drop_id and d.sold_out_at is null
                      and e.drop_id = :drop and e.account_id = :account and e.status in ('missed', 'claimed')
                      and not exists (select from holds h
                                      where h.drop_id = :drop and h.account_id = :account
                                        and h.status not in ('expired', 'failed'))
                    """)
                    .param("drop", dropId).param("account", accountId)
                    .update();
        }
    }

    public Optional<Entry> find(UUID dropId, UUID accountId) {
        return jdbc.sql("""
                select e.id, e.account_id, e.status, e.place, e.reserved, e.turn_ends_at, d.drawn_at is not null as drawn
                from entries e join drops d on d.id = e.drop_id
                where e.drop_id = :drop and e.account_id = :account
                """)
                .param("drop", dropId).param("account", accountId)
                .query(Entry.class)
                .optional();
    }

    /** The slow way to find a position, for when Redis can't answer. */
    public long countAhead(UUID dropId, long place) {
        return jdbc.sql("select count(*) from entries where drop_id = :drop and status = 'waiting' and place < :place")
                .param("drop", dropId).param("place", place)
                .query(Long.class)
                .single();
    }

    /** Everyone in the queue of a drop that has been drawn. */
    public List<Entry> waiting(UUID dropId) {
        return jdbc.sql("""
                select id, account_id, status, place, reserved, turn_ends_at, true as drawn
                from entries where drop_id = :drop and status = 'waiting'
                """)
                .param("drop", dropId)
                .query(Entry.class)
                .list();
    }

    public List<DueDraw> dueDraws() {
        return jdbc.sql("""
                select id as drop_id, drand_round from drops
                where opens_at <= clock_timestamp() and drawn_at is null
                """)
                .query(DueDraw.class)
                .list();
    }

    /** Puts the early entries in their random order. Returns false if another server already did. */
    @Transactional
    public boolean draw(UUID dropId, String randomness) {
        // This lock also waits for anyone who is still in the middle of joining.
        Optional<byte[]> seed = jdbc.sql("""
                select seed from drops
                where id = :drop and drawn_at is null and opens_at <= clock_timestamp()
                for update
                """)
                .param("drop", dropId)
                .query(byte[].class)
                .optional();
        if (seed.isEmpty()) {
            return false;
        }
        List<UUID> early = jdbc.sql("select id from entries where drop_id = :drop and early")
                .param("drop", dropId)
                .query(UUID.class)
                .list();
        UUID[] order = Draw.order(seed.get(), randomness, early).toArray(UUID[]::new);
        jdbc.sql("""
                update entries e set draw_place = o.place, place = o.place
                from unnest(:order) with ordinality as o(id, place)
                where e.id = o.id
                """)
                .param("order", order)
                .update();
        jdbc.sql("update drops set drand_randomness = :randomness, drawn_at = clock_timestamp() where id = :drop")
                .param("randomness", randomness).param("drop", dropId)
                .update();
        return true;
    }

    public List<UUID> dropsInProgress() {
        return jdbc.sql("""
                select id from drops d where drawn_at is not null and sold_out_at is null
                  and exists (select from entries where drop_id = d.id)
                """)
                .query(UUID.class)
                .list();
    }

    /**
     * Ends missed turns, then opens as many new ones as there are tickets for. Every open turn has its tickets
     * set aside, so nobody reaches the front and finds nothing. Returns true if this step found the drop sold out.
     */
    @Transactional
    public boolean advance(UUID dropId, Duration turnDuration) {
        boolean locked = jdbc.sql("""
                select 1 from drops where id = :drop and sold_out_at is null
                for no key update skip locked
                """)
                .param("drop", dropId)
                .query(Integer.class)
                .optional().isPresent();
        if (!locked) {
            return false; // sold out, or another server is doing this drop right now
        }
        jdbc.sql("""
                update entries set status = 'missed', reserved = 0
                where drop_id = :drop and status = 'open' and turn_ends_at <= clock_timestamp()
                """)
                .param("drop", dropId)
                .update();

        // One statement sees one moment, so a claim can't land between two of these counts.
        Count count = jdbc.sql("""
                select count(*) filter (where status = 'available') as available,
                       count(*) filter (where status = 'held')      as held,
                       count(*) filter (where status = 'sold')      as sold,
                       (select count(*) from entries where drop_id = :drop and status = 'open') as open_turns,
                       (select coalesce(sum(reserved), 0) from entries
                        where drop_id = :drop and status = 'open') as reserved
                from tickets where drop_id = :drop
                """)
                .param("drop", dropId)
                .query(Count.class)
                .single();
        if (count.available() + count.held() == 0) {
            finish(dropId);
            return true;
        }

        int spare = count.available() - count.reserved();
        open(dropId, spare / 2, 2, turnDuration);
        // A single ticket waits for a partner while one may still come back. Nobody should be
        // limited to one ticket only because of when their turn came up.
        if (spare == 1 && count.held() == 0 && count.openTurns() == 0) {
            open(dropId, 1, 1, turnDuration);
        }
        return false;
    }

    private void open(UUID dropId, int turns, int tickets, Duration turnDuration) {
        if (turns <= 0) {
            return;
        }
        jdbc.sql("""
                update entries set status = 'open', reserved = :tickets,
                       turn_ends_at = clock_timestamp() + :millis * interval '1 millisecond'
                where id in (select id from entries where drop_id = :drop and status = 'waiting'
                             order by place limit :turns for update)
                """)
                .param("drop", dropId).param("turns", turns).param("tickets", tickets)
                .param("millis", turnDuration.toMillis())
                .update();
    }

    private void finish(UUID dropId) {
        jdbc.sql("update drops set sold_out_at = clock_timestamp() where id = :drop").param("drop", dropId).update();
        jdbc.sql("update entries set status = 'sold_out' where drop_id = :drop and status in ('waiting', 'missed')")
                .param("drop", dropId)
                .update();
    }

    public List<UUID> openTurns(UUID dropId) {
        return jdbc.sql("select account_id from entries where drop_id = :drop and status = 'open'")
                .param("drop", dropId)
                .query(UUID.class)
                .list();
    }
}
