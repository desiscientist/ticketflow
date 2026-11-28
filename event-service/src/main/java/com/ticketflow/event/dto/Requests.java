package com.ticketflow.event.dto;

import com.ticketflow.event.domain.EventCategory;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Request bodies for the admin endpoints. Bean Validation rejects bad input with a 400 before any code runs. */
public final class Requests {

    private Requests() {
    }

    public record CreateVenueRequest(
            @NotBlank @Size(max = 200) String name,
            @NotBlank @Size(max = 100) String city,
            @NotEmpty @Size(max = 26) List<@Valid SectionSpec> sections) {
    }

    public record SectionSpec(
            @NotBlank @Pattern(regexp = "[A-Z0-9]{1,20}", message = "must be 1-20 uppercase letters or digits") String name,
            @Min(1) @Max(100) int rows,
            @Min(1) @Max(200) int seatsPerRow) {
    }

    public record CreateEventRequest(
            @NotNull Long venueId,
            @NotBlank @Size(max = 200) String name,
            @NotNull EventCategory category,
            @NotNull @Future Instant startsAt,
            @NotNull @PositiveOrZero Long defaultPriceCents,
            Map<String, @NotNull @PositiveOrZero Long> sectionPriceCents) {
    }
}
