package com.evendrop.payment;

/** "This payment may need attention." {@code authorized} means the provider has reserved the money. */
public record PaymentMessage(String intentId, boolean authorized) {
}
