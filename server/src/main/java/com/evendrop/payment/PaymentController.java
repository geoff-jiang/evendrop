package com.evendrop.payment;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.evendrop.payment.PaymentGateway.Payment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PaymentController {

    private final PaymentRepository payments;
    private final PaymentGateway gateway;

    PaymentController(PaymentRepository payments, PaymentGateway gateway) {
        this.payments = payments;
        this.gateway = gateway;
    }

    /** Starts the payment for a hold. The buyer then approves it directly with Stripe. */
    @PostMapping("/api/holds/{holdId}/payment")
    ResponseEntity<?> start(@PathVariable UUID holdId, @RequestHeader("X-Account-Id") UUID accountId) {
        Optional<Long> amount = payments.amountDue(holdId, accountId);
        if (amount.isPresent()) {
            Payment payment = gateway.create(holdId, amount.get());
            if (payments.attach(holdId, payment.intentId())) {
                return ResponseEntity.ok(payment);
            }
        }
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "hold_not_active"));
    }

    @ExceptionHandler
    ResponseEntity<?> providerDown(PaymentUnavailableException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", "1")
                .body(Map.of("error", "payment_unavailable"));
    }
}
