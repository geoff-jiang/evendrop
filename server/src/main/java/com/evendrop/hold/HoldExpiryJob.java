package com.evendrop.hold;

import java.util.List;
import java.util.Objects;

import com.evendrop.hold.HoldRepository.ExpiredHold;
import com.evendrop.payment.PaymentMessage;
import com.evendrop.payment.PaymentQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class HoldExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(HoldExpiryJob.class);
    private static final int BATCH_SIZE = 100;

    private final HoldRepository holds;
    private final PaymentQueue queue;

    HoldExpiryJob(HoldRepository holds, PaymentQueue queue) {
        this.holds = holds;
        this.queue = queue;
    }

    @Scheduled(fixedDelayString = "${evendrop.expiry-interval}")
    void expireOverdueHolds() {
        List<ExpiredHold> expired;
        do {
            expired = holds.expireDue(BATCH_SIZE);
            if (!expired.isEmpty()) {
                log.info("Released {} overdue holds", expired.size());
            }
            // Ask the worker to close any payment that was started, so it can't go through later.
            expired.stream().map(ExpiredHold::paymentIntentId).filter(Objects::nonNull)
                    .forEach(intentId -> queue.send(new PaymentMessage(intentId, false)));
        } while (expired.size() == BATCH_SIZE);
    }
}
