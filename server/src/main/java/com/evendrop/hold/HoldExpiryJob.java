package com.evendrop.hold;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class HoldExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(HoldExpiryJob.class);
    private static final int BATCH_SIZE = 100;

    private final HoldRepository holds;

    HoldExpiryJob(HoldRepository holds) {
        this.holds = holds;
    }

    @Scheduled(fixedDelayString = "${evendrop.expiry-interval}")
    void expireOverdueHolds() {
        int expired;
        do {
            expired = holds.expireDue(BATCH_SIZE);
            if (expired > 0) {
                log.info("Released {} overdue holds", expired);
            }
        } while (expired == BATCH_SIZE);
    }
}
