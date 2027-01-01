package com.evendrop.drop;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class DropRepository {

    public record DropSummary(UUID id, String name, int ticketCount, int available, int held, int sold) {
    }

    public record TicketView(int number, String status) {
    }

    private final JdbcClient jdbc;

    DropRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public UUID create(String name, int ticketCount) {
        UUID id = UUID.randomUUID();
        jdbc.sql("insert into drops (id, name, ticket_count) values (:id, :name, :count)")
                .param("id", id).param("name", name).param("count", ticketCount)
                .update();
        jdbc.sql("insert into tickets (drop_id, number) select :id, n from generate_series(1, :count) n")
                .param("id", id).param("count", ticketCount)
                .update();
        return id;
    }

    public Optional<DropSummary> find(UUID id) {
        return jdbc.sql("""
                select d.id, d.name, d.ticket_count,
                       count(*) filter (where t.status = 'available') as available,
                       count(*) filter (where t.status = 'held')      as held,
                       count(*) filter (where t.status = 'sold')      as sold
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
