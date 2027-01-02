package com.evendrop.payment;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty("evendrop.worker.enabled")
class PaymentWorker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(PaymentWorker.class);
    private static final int THREADS = 8;
    private static final Duration STUCK_AFTER = Duration.ofMinutes(1);

    private final PaymentQueue queue;
    private final PaymentProcessor processor;
    private final PaymentRepository payments;
    private volatile ExecutorService threads;

    PaymentWorker(PaymentQueue queue, PaymentProcessor processor, PaymentRepository payments) {
        this.queue = queue;
        this.processor = processor;
        this.payments = payments;
    }

    @Override
    public void start() {
        threads = Executors.newFixedThreadPool(THREADS);
        for (int i = 0; i < THREADS; i++) {
            threads.submit(this::run);
        }
    }

    private void run() {
        while (isRunning()) {
            try {
                queue.receive(processor::process);
            } catch (RuntimeException e) {
                if (isRunning()) {
                    log.warn("Queue unavailable: {}", e.toString());
                    sleep();
                }
            }
        }
    }

    /** Catches captures whose message was lost or gave up after too many tries. */
    @Scheduled(fixedDelay = 30_000)
    void requeueStuckCaptures() {
        for (String intentId : payments.stuckCaptures(STUCK_AFTER)) {
            queue.send(new PaymentMessage(intentId, true));
        }
    }

    @Override
    public void stop() {
        ExecutorService stopping = threads;
        threads = null;
        stopping.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return threads != null;
    }

    private static void sleep() {
        try {
            Thread.sleep(1_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
