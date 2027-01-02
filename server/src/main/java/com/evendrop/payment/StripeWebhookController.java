package com.evendrop.payment;

import com.evendrop.EvendropProperties;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.model.Event;
import com.stripe.net.Webhook;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
class StripeWebhookController {

    private static final String AUTHORIZED = "payment_intent.amount_capturable_updated";

    private final PaymentQueue queue;
    private final String secret;
    private final JsonMapper json;

    StripeWebhookController(PaymentQueue queue, EvendropProperties properties, JsonMapper json) {
        this.queue = queue;
        this.secret = properties.stripe().webhookSecret();
        this.json = json;
    }

    /** Answers 200 only once the event is safely queued. Otherwise Stripe sends it again. */
    @PostMapping("/api/stripe/events")
    ResponseEntity<Void> receive(@RequestBody String body, @RequestHeader("Stripe-Signature") String signature) {
        Event event;
        try {
            event = Webhook.constructEvent(body, signature, secret);
        } catch (SignatureVerificationException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }
        if (AUTHORIZED.equals(event.getType())) {
            String intentId = json.readTree(body).at("/data/object/id").asString();
            queue.send(new PaymentMessage(intentId, true));
        }
        return ResponseEntity.ok().build();
    }
}
