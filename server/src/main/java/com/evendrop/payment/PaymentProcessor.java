package com.evendrop.payment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Brings one payment up to date. It looks at where the hold stands now, not at what the message
 * said, so repeated, late or out-of-order messages all lead to the same result.
 */
@Service
public class PaymentProcessor {

    private static final Logger log = LoggerFactory.getLogger(PaymentProcessor.class);

    private final PaymentRepository payments;
    private final PaymentGateway gateway;

    PaymentProcessor(PaymentRepository payments, PaymentGateway gateway) {
        this.payments = payments;
        this.gateway = gateway;
    }

    public void process(PaymentMessage message) {
        String intentId = message.intentId();
        if (message.authorized()) {
            payments.startCapture(intentId);
        }
        switch (payments.status(intentId).orElse("unknown")) {
            case "capturing" -> capture(intentId);
            case "expired", "failed" -> gateway.cancel(intentId);
            case "unknown" -> log.warn("No hold for payment {}", intentId);
            default -> { } // already paid, or still waiting for the buyer
        }
    }

    private void capture(String intentId) {
        switch (gateway.capture(intentId)) {
            case CAPTURED -> payments.markPaid(intentId);
            case REFUSED -> payments.markFailed(intentId);
        }
    }
}
