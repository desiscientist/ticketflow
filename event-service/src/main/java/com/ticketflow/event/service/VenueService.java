package com.ticketflow.event.service;

import com.ticketflow.common.web.ApiException;
import com.ticketflow.event.domain.Venue;
import com.ticketflow.event.dto.Requests.CreateVenueRequest;
import com.ticketflow.event.dto.Requests.SectionSpec;
import com.ticketflow.event.dto.Views.SectionView;
import com.ticketflow.event.dto.Views.VenueView;
import com.ticketflow.event.repository.SeatRepository;
import com.ticketflow.event.repository.VenueRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
public class VenueService {

    private final VenueRepository venueRepository;
    private final SeatRepository seatRepository;

    public VenueService(VenueRepository venueRepository, SeatRepository seatRepository) {
        this.venueRepository = venueRepository;
        this.seatRepository = seatRepository;
    }

    /** Venue and all its seats in one transaction: no half-built venue is ever visible. */
    @Transactional
    public VenueView create(CreateVenueRequest request) {
        Set<String> names = new HashSet<>();
        for (SectionSpec section : request.sections()) {
            if (!names.add(section.name())) {
                throw ApiException.badRequest("DUPLICATE_SECTION", "Section " + section.name() + " is listed twice");
            }
        }
        Venue venue = venueRepository.save(new Venue(request.name(), request.city()));
        for (SectionSpec section : request.sections()) {
            seatRepository.createSection(venue.getId(), section.name(), section.rows(), section.seatsPerRow());
        }
        return toView(venue);
    }

    @Transactional(readOnly = true)
    public VenueView get(long id) {
        return toView(venueRepository.findById(id).orElseThrow(() -> ApiException.notFound("Venue", id)));
    }

    @Transactional(readOnly = true)
    public List<VenueView> list() {
        return venueRepository.findAll().stream().map(this::toView).toList();
    }

    private VenueView toView(Venue venue) {
        List<SectionView> sections = seatRepository.countBySection(venue.getId());
        long total = sections.stream().mapToLong(SectionView::seats).sum();
        return new VenueView(venue.getId(), venue.getName(), venue.getCity(), total, sections);
    }
}
