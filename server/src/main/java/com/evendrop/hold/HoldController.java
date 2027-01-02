package com.evendrop.hold;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.evendrop.account.SignedIn;
import com.evendrop.hold.ClaimResult.Busy;
import com.evendrop.hold.ClaimResult.Held;
import com.evendrop.hold.ClaimResult.LimitReached;
import com.evendrop.hold.ClaimResult.NoSuchDrop;
import com.evendrop.hold.ClaimResult.NotEnough;
import com.evendrop.hold.ClaimResult.NotYourTurn;
import com.evendrop.hold.HoldRepository.ExpiredHold;
import com.evendrop.hold.HoldRepository.HoldView;
import com.evendrop.payment.PaymentMessage;
import com.evendrop.payment.PaymentQueue;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
class HoldController {

    record ClaimRequest(@Min(1) @Max(2) int quantity) {
    }

    private final HoldService service;
    private final HoldRepository holds;
    private final PaymentQueue queue;

    HoldController(HoldService service, HoldRepository holds, PaymentQueue queue) {
        this.service = service;
        this.holds = holds;
        this.queue = queue;
    }

    @PostMapping("/drops/{dropId}/holds")
    ResponseEntity<?> claim(@PathVariable UUID dropId, @SignedIn UUID accountId,
            @Valid @RequestBody ClaimRequest request) {
        return switch (service.claim(dropId, accountId, request.quantity())) {
            case Held held -> ResponseEntity.status(HttpStatus.CREATED).body(held);
            case NotEnough(int available) -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "not_enough_tickets", "available", available));
            case LimitReached(int owned) -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "limit_reached", "owned", owned));
            case NotYourTurn() -> ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", "not_your_turn"));
            case Busy() -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header("Retry-After", "1")
                    .body(Map.of("error", "busy"));
            case NoSuchDrop() -> ResponseEntity.notFound().build();
        };
    }

    @GetMapping("/holds/{holdId}")
    HoldView get(@PathVariable UUID holdId, @SignedIn UUID accountId) {
        return holds.find(holdId, accountId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    /** Lets a buyer change their mind. Once the payment is being taken, it is too late. */
    @DeleteMapping("/holds/{holdId}")
    ResponseEntity<?> cancel(@PathVariable UUID holdId, @SignedIn UUID accountId) {
        Optional<ExpiredHold> ended = holds.cancel(holdId, accountId);
        if (ended.isEmpty()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "hold_not_active"));
        }
        // The buyer may have reserved money already, so ask the worker to release it.
        if (ended.get().paymentIntentId() != null) {
            queue.send(new PaymentMessage(ended.get().paymentIntentId(), false));
        }
        return ResponseEntity.noContent().build();
    }
}
