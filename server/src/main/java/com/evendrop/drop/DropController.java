package com.evendrop.drop;

import java.util.List;
import java.util.UUID;

import com.evendrop.drop.DropRepository.DropSummary;
import com.evendrop.drop.DropRepository.TicketView;
import jakarta.validation.Valid;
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

    record CreateDrop(@NotBlank String name, @Min(1) @Max(10_000) int ticketCount) {
    }

    private final DropRepository drops;

    DropController(DropRepository drops) {
        this.drops = drops;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    DropSummary create(@Valid @RequestBody CreateDrop request) {
        return get(drops.create(request.name(), request.ticketCount()));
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
