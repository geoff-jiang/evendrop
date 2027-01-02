package com.evendrop.payment;

/** The provider could not be reached or answered with something unexpected. Trying again may work. */
public class PaymentUnavailableException extends RuntimeException {

    PaymentUnavailableException(Throwable cause) {
        super(cause);
    }
}
