package com.evendrop.hold;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Every way a claim can end. */
public sealed interface ClaimResult {

    record Held(UUID holdId, List<Integer> ticketNumbers, Instant expiresAt) implements ClaimResult {
    }

    /** Fewer tickets are available than were asked for. */
    record NotEnough(int available) implements ClaimResult {
    }

    /** This would take the account over its limit for the drop. */
    record LimitReached(int owned) implements ClaimResult {
    }

    /** The drop has a waiting room, and this account may not take that many tickets now. */
    record NotYourTurn() implements ClaimResult {
    }

    /** Tickets exist, but other buyers kept them locked through every attempt. */
    record Busy() implements ClaimResult {
    }

    record NoSuchDrop() implements ClaimResult {
    }
}
