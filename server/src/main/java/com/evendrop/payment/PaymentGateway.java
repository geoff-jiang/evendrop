package com.evendrop.payment;

import java.util.UUID;

/** The payment provider. Every call may be repeated safely. Anything that might work later throws. */
public interface PaymentGateway {

    record Payment(String intentId, String clientSecret) {
    }

    enum CaptureResult { CAPTURED, REFUSED }

    /** Prepares a payment that only reserves the money once the buyer approves it. */
    Payment create(UUID holdId, long amountCents);

    /** Takes the reserved money. */
    CaptureResult capture(String intentId);

    /** Releases the reserved money, or stops the buyer from approving the payment later. */
    void cancel(String intentId);
}
