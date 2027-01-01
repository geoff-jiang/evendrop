package com.evendrop.payment;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Each step moves a hold from one status to the next, and only if it is still in the first. */
@Repository
class PaymentRepository {

    private final JdbcClient jdbc;

    PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The price of an active hold, or empty if there is nothing to pay for. */
    Optional<Long> amountDue(UUID holdId, UUID accountId) {
        return jdbc.sql("""
                select h.quantity * d.price_cents from holds h join drops d on d.id = h.drop_id
                where h.id = :id and h.account_id = :account
                  and h.status = 'active' and h.expires_at > clock_timestamp()
                """)
                .param("id", holdId).param("account", accountId)
                .query(Long.class)
                .optional();
    }

    /** False if the hold ended while the payment was being prepared. */
    boolean attach(UUID holdId, String intentId) {
        return jdbc.sql("""
                update holds set payment_intent_id = :intent
                where id = :id and status = 'active' and expires_at > clock_timestamp()
                """)
                .param("id", holdId).param("intent", intentId)
                .update() == 1;
    }

    /** From here on the hold can no longer expire. Does nothing if its time is already up. */
    void startCapture(String intentId) {
        jdbc.sql("""
                update holds set status = 'capturing', capturing_since = clock_timestamp()
                where payment_intent_id = :intent
                  and status = 'active' and expires_at > clock_timestamp()
                """)
                .param("intent", intentId)
                .update();
    }

    Optional<String> status(String intentId) {
        return jdbc.sql("select status from holds where payment_intent_id = :intent")
                .param("intent", intentId)
                .query(String.class)
                .optional();
    }

    @Transactional
    public void markPaid(String intentId) {
        finish(intentId, "paid", "update tickets set status = 'sold' where hold_id in (:holds)");
    }

    @Transactional
    public void markFailed(String intentId) {
        finish(intentId, "failed",
                "update tickets set status = 'available', hold_id = null where hold_id in (:holds)");
    }

    private void finish(String intentId, String status, String updateTickets) {
        List<UUID> holds = jdbc.sql("""
                update holds set status = :status
                where payment_intent_id = :intent and status = 'capturing'
                returning id
                """)
                .param("status", status).param("intent", intentId)
                .query(UUID.class)
                .list();
        if (!holds.isEmpty()) {
            jdbc.sql(updateTickets).param("holds", holds).update();
        }
    }

    List<String> stuckCaptures(Duration olderThan) {
        return jdbc.sql("""
                select payment_intent_id from holds
                where status = 'capturing'
                  and capturing_since < clock_timestamp() - :millis * interval '1 millisecond'
                limit 100
                """)
                .param("millis", olderThan.toMillis())
                .query(String.class)
                .list();
    }
}
