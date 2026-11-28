package com.ticketflow.event.web;

import com.ticketflow.event.dto.Requests.CreateVenueRequest;
import com.ticketflow.event.dto.Views.VenueView;
import com.ticketflow.event.service.VenueService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;

@RestController
@RequestMapping("/api/venues")
@Validated
public class VenueController {

    private final VenueService venueService;

    public VenueController(VenueService venueService) {
        this.venueService = venueService;
    }

    /** Admin only (enforced by the gateway). */
    @PostMapping
    public ResponseEntity<VenueView> create(@Valid @RequestBody CreateVenueRequest request) {
        VenueView created = venueService.create(request);
        return ResponseEntity.created(URI.create("/api/venues/" + created.id())).body(created);
    }

    @GetMapping
    public List<VenueView> list() {
        return venueService.list();
    }

    @GetMapping("/{venueId}")
    public VenueView get(@PathVariable @Min(1) long venueId) {
        return venueService.get(venueId);
    }
}
