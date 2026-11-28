package com.ticketflow.common.web;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;

import java.sql.SQLTransientConnectionException;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void exhaustedConnectionPoolIsA503WithRetryAfter() {
        // What Spring throws when Hikari cannot hand out a connection in time.
        Exception ex = new IllegalStateException("Could not open JPA EntityManager for transaction",
                new SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out after 3000ms"));

        ResponseEntity<ProblemDetail> response = handler.handleUnexpected(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        assertThat(response.getBody().getProperties()).containsEntry("code", "SERVICE_BUSY");
    }

    @Test
    void otherUnexpectedErrorsAreA500WithoutInternals() {
        ResponseEntity<ProblemDetail> response = handler.handleUnexpected(new NullPointerException("secret detail"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody().getDetail()).doesNotContain("secret");
    }

    @Test
    void apiExceptionsKeepTheirStatusAndCode() {
        ResponseEntity<ProblemDetail> response = handler.handleApi(ApiException.notFound("Event", 9));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().getProperties()).containsEntry("code", "NOT_FOUND");
    }
}
