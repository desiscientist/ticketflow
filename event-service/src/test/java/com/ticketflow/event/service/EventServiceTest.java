package com.ticketflow.event.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketflow.common.web.ApiException;
import com.ticketflow.event.domain.SeatStatus;
import com.ticketflow.event.dto.Views.Availability;
import com.ticketflow.event.dto.Views.SectionStatusCount;
import com.ticketflow.event.repository.EventRepository;
import com.ticketflow.event.repository.EventSeatRepository;
import com.ticketflow.event.repository.VenueRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EventServiceTest {

    @Mock EventRepository eventRepository;
    @Mock EventSeatRepository eventSeatRepository;
    @Mock VenueRepository venueRepository;

    private EventService service;

    @BeforeEach
    void setUp() {
        service = new EventService(eventRepository, eventSeatRepository, venueRepository, new ObjectMapper(), Clock.systemUTC());
    }

    @Test
    void availabilityAddsUpSectionsAndStatuses() {
        when(eventRepository.existsById(1L)).thenReturn(true);
        when(eventSeatRepository.countBySectionAndStatus(1L)).thenReturn(List.of(
                new SectionStatusCount("A", SeatStatus.AVAILABLE, 90, 15000),
                new SectionStatusCount("A", SeatStatus.HELD, 6, 15000),
                new SectionStatusCount("A", SeatStatus.BOOKED, 4, 15000),
                new SectionStatusCount("B", SeatStatus.AVAILABLE, 100, 10000)));

        Availability a = service.availability(1L);

        assertThat(a.total()).isEqualTo(200);
        assertThat(a.available()).isEqualTo(190);
        assertThat(a.held()).isEqualTo(6);
        assertThat(a.booked()).isEqualTo(4);
        assertThat(a.sections()).hasSize(2);
        assertThat(a.sections().get(0).section()).isEqualTo("A");
        assertThat(a.sections().get(0).available()).isEqualTo(90);
        assertThat(a.sections().get(0).total()).isEqualTo(100);
        assertThat(a.sections().get(1).minPriceCents()).isEqualTo(10000);
    }

    @Test
    void unknownEventIs404() {
        when(eventRepository.existsById(99L)).thenReturn(false);

        assertThatThrownBy(() -> service.availability(99L))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("NOT_FOUND");
    }
}
