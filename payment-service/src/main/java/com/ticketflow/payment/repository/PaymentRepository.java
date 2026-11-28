package com.ticketflow.payment.repository;

import com.ticketflow.payment.domain.Payment;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;
import java.util.UUID;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    /**
     * SELECT ... FOR UPDATE: serialises the "charge finished" and "booking cancelled" handlers
     * on the same payment, so a refund decision always sees the latest status.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.bookingId = :bookingId")
    Optional<Payment> lockByBookingId(UUID bookingId);

    Optional<Payment> findByBookingId(UUID bookingId);
}
