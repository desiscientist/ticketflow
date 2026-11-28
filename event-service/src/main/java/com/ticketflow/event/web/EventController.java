package com.ticketflow.event.web;

import com.ticketflow.event.domain.EventCategory;
import com.ticketflow.event.dto.Requests.CreateEventRequest;
import com.ticketflow.event.dto.Views.Availability;
import com.ticketflow.event.dto.Views.EventDetails;
import com.ticketflow.event.dto.Views.EventSummary;
import com.ticketflow.event.dto.Views.PageView;
import com.ticketflow.event.dto.Views.SeatMap;
import com.ticketflow.event.dto.Views.SeatView;
import com.ticketflow.event.service.EventService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;

/** Thin controller: parse and validate input, delegate to the service, shape the HTTP response. */
@RestController
@RequestMapping("/api/events")
@Validated
public class EventController {

    private final EventService eventService;

    public EventController(EventService eventService) {
        this.eventService = eventService;
    }

    /** Admin only (enforced by the gateway). */
    @PostMapping
    public ResponseEntity<EventDetails> create(@Valid @RequestBody CreateEventRequest request) {
        EventDetails created = eventService.create(request);
        return ResponseEntity.created(URI.create("/api/events/" + created.id())).body(created);
    }

    @GetMapping
    public PageView<EventSummary> list(@RequestParam(required = false) EventCategory category,
                                       @RequestParam(defaultValue = "0") @Min(0) @Max(1000) int page,
                                       @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return eventService.list(category, page, size);
    }

    @GetMapping("/{eventId}")
    public EventDetails get(@PathVariable @Min(1) long eventId) {
        return eventService.get(eventId);
    }

    /** The live seat map. Optional section filter is applied to the cached full map. */
    @GetMapping("/{eventId}/seats")
    public SeatMap seats(@PathVariable @Min(1) long eventId,
                         @RequestParam(required = false) String section) {
        SeatMap map = eventService.seatMap(eventId);
        if (section == null || section.isBlank()) {
            return map;
        }
        List<SeatView> filtered = map.seats().stream().filter(s -> s.section().equalsIgnoreCase(section)).toList();
        return new SeatMap(eventId, filtered);
    }

    @GetMapping("/{eventId}/availability")
    public Availability availability(@PathVariable @Min(1) long eventId) {
        return eventService.availability(eventId);
    }
}
