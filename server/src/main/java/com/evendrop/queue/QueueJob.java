package com.evendrop.queue;

import java.time.Duration;
import java.util.UUID;

import com.evendrop.EvendropProperties;
import com.evendrop.queue.EntryRepository.DueDraw;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs on every server. Locks in Postgres make sure each step happens once. */
@Component
class QueueJob {

    private static final Logger log = LoggerFactory.getLogger(QueueJob.class);

    private final EntryRepository entries;
    private final LiveQueue live;
    private final Drand drand;
    private final Duration turnDuration;

    QueueJob(EntryRepository entries, LiveQueue live, Drand drand, EvendropProperties properties) {
        this.entries = entries;
        this.live = live;
        this.drand = drand;
        this.turnDuration = properties.waitingRoom().turnDuration();
    }

    /** If drand is late, this tries again next time. It never falls back to another round. */
    @Scheduled(fixedDelay = 1_000)
    void drawDueDrops() {
        for (DueDraw due : entries.dueDraws()) {
            if (Drand.timeOf(due.drandRound()).toEpochMilli() <= System.currentTimeMillis()) {
                drand.randomness(due.drandRound()).ifPresent(randomness -> {
                    if (entries.draw(due.dropId(), randomness)) {
                        log.info("Drew the order for drop {}", due.dropId());
                    }
                });
            }
        }
    }

    @Scheduled(fixedDelay = 1_000)
    void advanceQueues() {
        for (UUID dropId : entries.dropsInProgress()) {
            if (entries.advance(dropId, turnDuration)) {
                live.forget(dropId);
                log.info("Drop {} is sold out", dropId);
                continue;
            }
            live.rebuildIfNeeded(dropId);
            // Every second, not only when a turn opens, so a removal that got lost is repaired.
            live.remove(dropId, entries.openTurns(dropId));
        }
    }
}
