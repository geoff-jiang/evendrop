package com.evendrop.payment;

import java.util.UUID;

import com.evendrop.EvendropProperties;
import com.stripe.StripeClient;
import com.stripe.exception.CardException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.StripeException;
import com.stripe.model.PaymentIntent;
import com.stripe.net.RequestOptions;
import com.stripe.param.PaymentIntentCreateParams;
import org.springframework.stereotype.Component;

@Component
class StripeGateway implements PaymentGateway {

    private final StripeClient stripe;
    private final String currency;

    StripeGateway(EvendropProperties properties) {
        var config = properties.stripe();
        this.stripe = StripeClient.builder().setApiKey(config.apiKey()).setApiBase(config.apiBase()).build();
        this.currency = config.currency();
    }

    @Override
    public Payment create(UUID holdId, long amountCents) {
        var params = PaymentIntentCreateParams.builder()
                .setAmount(amountCents)
                .setCurrency(currency)
                .setCaptureMethod(PaymentIntentCreateParams.CaptureMethod.MANUAL)
                .addAllowedPaymentMethodType(PaymentIntentCreateParams.AllowedPaymentMethodType.CARD)
                .putMetadata("hold_id", holdId.toString())
                .build();
        // Asking twice for the same hold returns the same payment instead of creating a second one.
        var once = RequestOptions.builder().setIdempotencyKey("hold-" + holdId).build();
        try {
            PaymentIntent intent = stripe.v1().paymentIntents().create(params, once);
            return new Payment(intent.getId(), intent.getClientSecret());
        } catch (StripeException e) {
            throw new PaymentUnavailableException(e);
        }
    }

    @Override
    public CaptureResult capture(String intentId) {
        try {
            stripe.v1().paymentIntents().capture(intentId);
            return CaptureResult.CAPTURED;
        } catch (CardException e) {
            return CaptureResult.REFUSED;
        } catch (InvalidRequestException e) {
            // Stripe captures a payment only once. Usually an earlier attempt worked and we never
            // heard back, so look at what became of the payment.
            return resultSoFar(intentId, e);
        } catch (StripeException e) {
            throw new PaymentUnavailableException(e);
        }
    }

    @Override
    public void cancel(String intentId) {
        try {
            if (!"canceled".equals(stripe.v1().paymentIntents().retrieve(intentId).getStatus())) {
                stripe.v1().paymentIntents().cancel(intentId);
            }
        } catch (StripeException e) {
            throw new PaymentUnavailableException(e);
        }
    }

    private CaptureResult resultSoFar(String intentId, StripeException cause) {
        try {
            return switch (stripe.v1().paymentIntents().retrieve(intentId).getStatus()) {
                case "succeeded" -> CaptureResult.CAPTURED;
                case "requires_capture" -> throw new PaymentUnavailableException(cause);
                default -> CaptureResult.REFUSED;
            };
        } catch (StripeException e) {
            throw new PaymentUnavailableException(e);
        }
    }
}
