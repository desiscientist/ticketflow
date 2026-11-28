package com.ticketflow.event.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketflow.common.web.ApiException;
import com.ticketflow.event.domain.Event;
import com.ticketflow.event.domain.EventCategory;
import com.ticketflow.event.domain.Venue;
import com.ticketflow.event.dto.Requests.CreateEventRequest;
import com.ticketflow.event.dto.Views.Availability;
import com.ticketflow.event.dto.Views.EventCatalog;
import com.ticketflow.event.dto.Views.EventDetails;
import com.ticketflow.event.dto.Views.EventSummary;
import com.ticketflow.event.dto.Views.PageView;
import com.ticketflow.event.dto.Views.SeatMap;
import com.ticketflow.event.dto.Views.SectionAvailability;
import com.ticketflow.event.dto.Views.SectionStatusCount;
import com.ticketflow.event.repository.EventRepository;
import com.ticketflow.event.repository.EventSeatRepository;
import com.ticketflow.event.repository.VenueRepository;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read side of the catalogue, plus event creation.
 *
 * <p>Reads are cached in Redis (Phase 6). {@code sync = true} means that when a hot key
 * expires, only ONE thread per instance rebuilds it while the others wait for the result,
 * instead of 500 concurrent requests all hitting Postgres at once (a "cache stampede").
 */
@Service
public class EventService {

    private final EventRepository eventRepository;
    private final EventSeatRepository eventSeatRepository;
    private final VenueRepository venueRepository;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public EventService(EventRepository eventRepository, EventSeatRepository eventSeatRepository,
                        VenueRepository venueRepository, ObjectMapper objectMapper, Clock clock) {
        this.eventRepository = eventRepository;
        this.eventSeatRepository = eventSeatRepository;
        this.venueRepository = venueRepository;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /** A new event changes the listings, so every cached listing page is evicted. */
    @Transactional
    @CacheEvict(cacheNames = CacheNames.EVENT_LIST, allEntries = true)
    public EventDetails create(CreateEventRequest request) {
        Venue venue = venueRepository.findById(request.venueId())
                .orElseThrow(() -> ApiException.notFound("Venue", request.venueId()));
        Event event = eventRepository.save(new Event(venue, request.name(), request.category(), request.startsAt()));

        Map<String, Long> prices = request.sectionPriceCents() == null ? Map.of() : request.sectionPriceCents();
        int seats = eventSeatRepository.createForEvent(
                event.getId(), venue.getId(), toJson(prices), request.defaultPriceCents());
        if (seats == 0) {
            throw ApiException.badRequest("VENUE_HAS_NO_SEATS", "Venue " + venue.getId() + " has no seats");
        }
        return toDetails(event);
    }

    @Transactional(readOnly = true)
    @Cacheable(cacheNames = CacheNames.EVENT_LIST, key = "(#category ?: 'ALL') + ':' + #page + ':' + #size", sync = true)
    public PageView<EventSummary> list(EventCategory category, int page, int size) {
        PageRequest pageable = PageRequest.of(page, size, Sort.by("startsAt").ascending());
        Instant now = Instant.now(clock);
        Page<Event> result = category == null
                ? eventRepository.findByStartsAtAfter(now, pageable)
                : eventRepository.findByCategoryAndStartsAtAfter(category, now, pageable);
        List<EventSummary> content = result.getContent().stream().map(EventService::toSummary).toList();
        return new PageView<>(content, page, size, result.getTotalElements(), result.getTotalPages());
    }

    @Transactional(readOnly = true)
    @Cacheable(cacheNames = CacheNames.EVENT_DETAILS, key = "#eventId", sync = true)
    public EventDetails get(long eventId) {
        return toDetails(findEvent(eventId));
    }

    @Transactional(readOnly = true)
    @Cacheable(cacheNames = CacheNames.SEAT_MAP, key = "#eventId", sync = true)
    public SeatMap seatMap(long eventId) {
        requireExists(eventId);
        return new SeatMap(eventId, eventSeatRepository.findSeatMap(eventId));
    }

    @Transactional(readOnly = true)
    @Cacheable(cacheNames = CacheNames.AVAILABILITY, key = "#eventId", sync = true)
    public Availability availability(long eventId) {
        requireExists(eventId);
        Map<String, long[]> bySection = new LinkedHashMap<>(); // section -> [total, available, minPrice]
        long available = 0, held = 0, booked = 0;
        for (SectionStatusCount row : eventSeatRepository.countBySectionAndStatus(eventId)) {
            long[] acc = bySection.computeIfAbsent(row.section(), s -> new long[]{0, 0, Long.MAX_VALUE});
            acc[0] += row.count();
            acc[2] = Math.min(acc[2], row.minPriceCents());
            switch (row.status()) {
                case AVAILABLE -> {
                    acc[1] += row.count();
                    available += row.count();
                }
                case HELD -> held += row.count();
                case BOOKED -> booked += row.count();
            }
        }
        List<SectionAvailability> sections = bySection.entrySet().stream()
                .map(e -> new SectionAvailability(e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2]))
                .toList();
        return new Availability(eventId, available + held + booked, available, held, booked, sections);
    }

    /** Seat ids and prices for booking-service. Never changes after creation, so it caches very well. */
    @Transactional(readOnly = true)
    @Cacheable(cacheNames = CacheNames.CATALOG, key = "#eventId", sync = true)
    public EventCatalog catalog(long eventId) {
        Event event = findEvent(eventId);
        return new EventCatalog(eventId, event.getStatus(), event.getStartsAt(), eventSeatRepository.findCatalog(eventId));
    }

    private Event findEvent(long eventId) {
        return eventRepository.findWithVenueById(eventId).orElseThrow(() -> ApiException.notFound("Event", eventId));
    }

    private void requireExists(long eventId) {
        if (!eventRepository.existsById(eventId)) {
            throw ApiException.notFound("Event", eventId);
        }
    }

    private EventDetails toDetails(Event e) {
        Long min = eventSeatRepository.minPrice(e.getId());
        Long max = eventSeatRepository.maxPrice(e.getId());
        return new EventDetails(e.getId(), e.getName(), e.getCategory(), e.getStartsAt(), e.getStatus(),
                e.getVenue().getId(), e.getVenue().getName(), e.getVenue().getCity(),
                eventSeatRepository.countSeats(e.getId()), min == null ? 0 : min, max == null ? 0 : max);
    }

    private static EventSummary toSummary(Event e) {
        return new EventSummary(e.getId(), e.getName(), e.getCategory(), e.getStartsAt(), e.getStatus(),
                e.getVenue().getId(), e.getVenue().getName(), e.getVenue().getCity());
    }

    private String toJson(Map<String, Long> prices) {
        try {
            return objectMapper.writeValueAsString(prices);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
