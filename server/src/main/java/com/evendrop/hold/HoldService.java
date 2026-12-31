package com.evendrop.hold;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import com.evendrop.EvendropProperties;
import com.evendrop.hold.ClaimResult.Busy;
import com.evendrop.hold.ClaimResult.Held;
import com.evendrop.hold.ClaimResult.NoSuchDrop;
import com.evendrop.hold.ClaimResult.NotEnough;
import org.springframework.stereotype.Service;

@Service
public class HoldService {

    /** How long to keep trying while tickets are locked but not yet gone. */
    private static final Duration PATIENCE = Duration.ofSeconds(3);

    private final HoldRepository holds;
    private final EvendropProperties properties;

    HoldService(HoldRepository holds, EvendropProperties properties) {
        this.holds = holds;
        this.properties = properties;
    }

    public ClaimResult claim(UUID dropId, UUID accountId, int quantity) {
        long firstMiss = 0;
        for (int attempt = 1;; attempt++) {
            Optional<Held> held = holds.tryClaim(dropId, accountId, quantity, properties.holdDuration());
            if (held.isPresent()) {
                return held.get();
            }
            // Coming up short means either "sold out" or "locked by someone who may yet back out".
            // Only the first is final, so look before telling the buyer there is nothing left.
            Optional<Integer> available = holds.countAvailable(dropId);
            if (available.isEmpty()) {
                return new NoSuchDrop();
            }
            if (available.get() < quantity) {
                return new NotEnough(available.get());
            }
            if (attempt == 1) {
                firstMiss = System.nanoTime();
            } else if (System.nanoTime() - firstMiss > PATIENCE.toNanos()) {
                return new Busy();
            }
            pause(attempt);
        }
    }

    /** Waits a little longer each time, by a random amount so that retries do not arrive together. */
    private static void pause(int attempt) {
        try {
            Thread.sleep(Duration.ofMillis(ThreadLocalRandom.current().nextLong(5, Math.min(200, 20L * attempt))));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
