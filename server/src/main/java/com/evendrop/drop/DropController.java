package com.evendrop.drop;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.evendrop.EvendropProperties;
import com.evendrop.account.SignedIn;
import com.evendrop.drop.DropRepository.DropSummary;
import com.evendrop.drop.DropRepository.TicketView;
import com.evendrop.queue.Drand;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/drops")
class DropController {

    /** With an opening time, the drop gets a waiting room and a draw. */
    record CreateDrop(@NotBlank String name, @Min(1) @Max(10_000) int ticketCount, @Future Instant opensAt) {
    }

    private final DropRepository drops;
    private final Duration drawDelay;

    DropController(DropRepository drops, EvendropProperties properties) {
        this.drops = drops;
        this.drawDelay = properties.waitingRoom().drawDelay();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    DropSummary create(@Valid @RequestBody CreateDrop request, @SignedIn UUID accountId) {
        Instant opensAt = request.opensAt();
        UUID id = opensAt == null
                ? drops.create(request.name(), request.ticketCount())
                : drops.create(request.name(), request.ticketCount(), opensAt, Drand.roundAt(opensAt.plus(drawDelay)));
        drops.setOrganizer(id, accountId);
        return get(id);
    }

    @GetMapping("/{id}")
    DropSummary get(@PathVariable UUID id) {
        return drops.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping("/{id}/tickets")
    List<TicketView> tickets(@PathVariable UUID id) {
        return drops.tickets(id);
    }
}
