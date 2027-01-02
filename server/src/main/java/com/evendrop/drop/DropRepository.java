package com.evendrop.drop;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.evendrop.queue.Draw;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class DropRepository {

    public record DropSummary(UUID id, String name, int ticketCount, int available, int held, int sold,
            Instant opensAt) {
    }

    public record TicketView(int number, String status) {
    }

    private final JdbcClient jdbc;
    private final SecureRandom random = new SecureRandom();

    DropRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** A drop without a waiting room: whoever claims first gets the tickets. */
    @Transactional
    public UUID create(String name, int ticketCount) {
        UUID id = UUID.randomUUID();
        jdbc.sql("insert into drops (id, name, ticket_count) values (:id, :name, :count)")
                .param("id", id).param("name", name).param("count", ticketCount)
                .update();
        addTickets(id, ticketCount);
        return id;
    }

    /**
     * A drop with a waiting room. Everything that decides the draw is fixed now: the seed, whose fingerprint
     * is public, and the drand round, whose number nobody can know until after entries close.
     */
    @Transactional
    public UUID create(String name, int ticketCount, Instant opensAt, long drandRound) {
        UUID id = UUID.randomUUID();
        byte[] seed = new byte[32];
        random.nextBytes(seed);
        jdbc.sql("""
                insert into drops (id, name, ticket_count, opens_at, seed, seed_hash, drand_round)
                values (:id, :name, :count, :opens, :seed, :hash, :round)
                """)
                .param("id", id).param("name", name).param("count", ticketCount)
                .param("opens", OffsetDateTime.ofInstant(opensAt, ZoneOffset.UTC))
                .param("seed", seed).param("hash", Draw.fingerprint(seed)).param("round", drandRound)
                .update();
        addTickets(id, ticketCount);
        return id;
    }

    void setOrganizer(UUID id, UUID accountId) {
        jdbc.sql("update drops set organizer_id = :account where id = :id")
                .param("account", accountId).param("id", id)
                .update();
    }

    private void addTickets(UUID id, int ticketCount) {
        jdbc.sql("insert into tickets (drop_id, number) select :id, n from generate_series(1, :count) n")
                .param("id", id).param("count", ticketCount)
                .update();
    }

    public Optional<DropSummary> find(UUID id) {
        return jdbc.sql("""
                select d.id, d.name, d.ticket_count,
                       count(*) filter (where t.status = 'available') as available,
                       count(*) filter (where t.status = 'held')      as held,
                       count(*) filter (where t.status = 'sold')      as sold,
                       d.opens_at
                from drops d join tickets t on t.drop_id = d.id
                where d.id = :id
                group by d.id
                """)
                .param("id", id)
                .query(DropSummary.class)
                .optional();
    }

    public List<TicketView> tickets(UUID id) {
        return jdbc.sql("select number, status from tickets where drop_id = :id order by number")
                .param("id", id)
                .query(TicketView.class)
                .list();
    }
}
