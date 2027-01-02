package com.evendrop.hold;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.evendrop.hold.ClaimResult.Held;
import com.evendrop.hold.ClaimResult.LimitReached;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Each public method is one transaction. */
@Repository
public class HoldRepository {

    public record HoldView(UUID id, UUID dropId, int quantity, String status, Instant expiresAt) {
    }

    private record LockedTicket(long id, int number) {
    }

    private static final int MAX_PER_ACCOUNT = 2;

    private final JdbcClient jdbc;

    HoldRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Holds exactly {@code quantity} tickets, or changes nothing. Empty means too few were free and unlocked. */
    @Transactional
    public Optional<ClaimResult> tryClaim(UUID dropId, UUID accountId, int quantity, Duration duration) {
        // One claim at a time per account and drop. Without this, claims sent together would all
        // count the same total before any of them had added to it.
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .param("key", dropId + ":" + accountId)
                .query(rs -> { });
        int owned = jdbc.sql("""
                select coalesce(sum(quantity), 0) from holds
                where drop_id = :drop and account_id = :account and status not in ('expired', 'failed')
                """)
                .param("drop", dropId).param("account", accountId)
                .query(Integer.class)
                .single();
        if (owned + quantity > MAX_PER_ACCOUNT) {
            return Optional.of(new LimitReached(owned));
        }

        // SKIP LOCKED steps over tickets another claim is taking right now, so nobody waits.
        // The locks last until this transaction ends.
        List<LockedTicket> tickets = jdbc.sql("""
                select id, number from tickets
                where drop_id = :drop and status = 'available'
                order by number
                limit :quantity
                for update skip locked
                """)
                .param("drop", dropId).param("quantity", quantity)
                .query(LockedTicket.class)
                .list();
        if (tickets.size() < quantity) {
            return Optional.empty(); // nothing was written; any locks are dropped on return
        }

        UUID holdId = UUID.randomUUID();
        // The database sets the deadline, so servers with different clocks still agree on it.
        Instant expiresAt = jdbc.sql("""
                insert into holds (id, drop_id, account_id, quantity, status, expires_at)
                values (:id, :drop, :account, :quantity, 'active',
                        clock_timestamp() + :millis * interval '1 millisecond')
                returning expires_at
                """)
                .param("id", holdId).param("drop", dropId).param("account", accountId)
                .param("quantity", quantity).param("millis", duration.toMillis())
                .query(OffsetDateTime.class)
                .single()
                .toInstant();
        jdbc.sql("update tickets set status = 'held', hold_id = :hold where id in (:ids)")
                .param("hold", holdId)
                .param("ids", tickets.stream().map(LockedTicket::id).toList())
                .update();
        return Optional.of(new Held(holdId, tickets.stream().map(LockedTicket::number).toList(), expiresAt));
    }

    /** Tickets not yet committed to anyone, or empty if the drop does not exist. */
    public Optional<Integer> countAvailable(UUID dropId) {
        return jdbc.sql("""
                select (select count(*) from tickets where drop_id = d.id and status = 'available')
                from drops d where d.id = :drop
                """)
                .param("drop", dropId)
                .query(Integer.class)
                .optional();
    }

    /** A hold that just ended. {@code paymentIntentId} is null if the buyer never started to pay. */
    public record ExpiredHold(UUID id, String paymentIntentId) {
    }

    /** Puts tickets from overdue holds back on sale. Safe to run on several servers at once. */
    @Transactional
    public List<ExpiredHold> expireDue(int batchSize) {
        // clock_timestamp() is the time now; now() would be the time this transaction started.
        List<ExpiredHold> due = jdbc.sql("""
                update holds set status = 'expired'
                where id in (
                    select id from holds
                    where status = 'active' and expires_at <= clock_timestamp()
                    order by expires_at
                    limit :batch
                    for update skip locked)
                returning id, payment_intent_id
                """)
                .param("batch", batchSize)
                .query(ExpiredHold.class)
                .list();
        if (!due.isEmpty()) {
            jdbc.sql("update tickets set status = 'available', hold_id = null where hold_id in (:ids)")
                    .param("ids", due.stream().map(ExpiredHold::id).toList())
                    .update();
        }
        return due;
    }

    /** Gives the tickets back early. Empty if the hold has already ended or belongs to someone else. */
    @Transactional
    public Optional<ExpiredHold> cancel(UUID holdId, UUID accountId) {
        Optional<ExpiredHold> ended = jdbc.sql("""
                update holds set status = 'expired'
                where id = :id and account_id = :account and status = 'active'
                returning id, payment_intent_id
                """)
                .param("id", holdId).param("account", accountId)
                .query(ExpiredHold.class)
                .optional();
        if (ended.isPresent()) {
            jdbc.sql("update tickets set status = 'available', hold_id = null where hold_id = :id")
                    .param("id", holdId)
                    .update();
        }
        return ended;
    }

    public Optional<HoldView> find(UUID holdId, UUID accountId) {
        return jdbc.sql("""
                select id, drop_id, quantity, status, expires_at from holds
                where id = :id and account_id = :account
                """)
                .param("id", holdId).param("account", accountId)
                .query(HoldView.class)
                .optional();
    }
}
