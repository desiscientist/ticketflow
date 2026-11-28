package com.ticketflow.event.web;

import com.ticketflow.event.dto.Views.EventCatalog;
import com.ticketflow.event.service.EventService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Service-to-service endpoint for booking-service. It lives under /internal, which the
 * gateway does not route, so clients on the internet can never reach it.
 */
@RestController
@RequestMapping("/internal/events")
public class InternalCatalogController {

    private final EventService eventService;

    public InternalCatalogController(EventService eventService) {
        this.eventService = eventService;
    }

    @GetMapping("/{eventId}/catalog")
    public EventCatalog catalog(@PathVariable long eventId) {
        return eventService.catalog(eventId);
    }
}
