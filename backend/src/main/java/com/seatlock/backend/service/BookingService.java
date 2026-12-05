package com.seatlock.backend.service;

import com.seatlock.backend.model.Booking;
import com.seatlock.backend.model.Seat;
import com.seatlock.backend.repository.BookingRepository;
import com.seatlock.backend.repository.EventRepository;
import com.seatlock.backend.repository.SeatRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@Service
public class BookingService {

    private static final Logger log = LoggerFactory.getLogger(BookingService.class);
    private static final List<String> ACTIVE_BOOKING_STATUSES = List.of("CONFIRMED", "PENDING");

    private final BookingRepository bookingRepository;
    private final SeatRepository seatRepository;
    private final SeatLockService seatLockService;
    private final EventRepository eventRepository;

    public BookingService(
            BookingRepository bookingRepository,
            SeatRepository seatRepository,
            SeatLockService seatLockService,
            EventRepository eventRepository) {
        this.bookingRepository = bookingRepository;
        this.seatRepository = seatRepository;
        this.seatLockService = seatLockService;
        this.eventRepository = eventRepository;
    }

    @Transactional
    public Booking createBooking(Booking booking) {

        // 1. Idempotency Check Requirements
        if (booking.getIdempotencyKey() == null || booking.getIdempotencyKey().trim().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency key is required");
        }

        // Fast path query (non-blocking)
        java.util.Optional<Booking> existingBooking = bookingRepository
                .findByIdempotencyKey(booking.getIdempotencyKey());
        if (existingBooking.isPresent()) {
            return existingBooking.get();
        }

        // Find the seat by seatId with Pessimistic Lock
        Seat seat = seatRepository.findByIdForUpdate(booking.getSeatId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Seat not found"));

        // 2. Double-check Idempotency after acquiring the DB lock.
        // If two equivalent requests hit this exact line sequentially, the latter
        // safely escapes natively!
        existingBooking = bookingRepository.findByIdempotencyKey(booking.getIdempotencyKey());
        if (existingBooking.isPresent()) {
            return existingBooking.get();
        }

        // Verify the event exists
        if (!eventRepository.existsById(booking.getEventId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Event not found");
        }

        // Verify the seat belongs to the requested event
        if (!seat.getEventId().equals(booking.getEventId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Seat does not belong to this event");
        }

        // Check whether the seat is already booked
        if (!"AVAILABLE".equals(seat.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Seat is already booked");
        }

        // Attempt the Redis lock
        boolean locked = seatLockService.lockSeat(booking.getSeatId());
        if (!locked) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Seat is already locked");
        }

        // Update seat status
        seat.setStatus("BOOKED");
        seatRepository.save(seat);

        // Booking fields: id, seatId, eventId, status, createdAt, idempotencyKey
        booking.setStatus("PENDING");

        try {
            return bookingRepository.saveAndFlush(booking);
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            // Transaction is marked for rollback! Do not attempt further DB queries.
            // Absolute catch-all safety net for completely different seatIds using
            // identically malformed Idempotency constraints
            seatLockService.unlockSeat(booking.getSeatId());
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Concurrent idempotency conflict detected");
        }
    }

    public Booking getBookingById(Integer bookingId) {
        return bookingRepository.findById(bookingId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Booking not found"));
    }

    @Transactional
    public Booking confirmBooking(Integer bookingId) {
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Booking not found"));

        if (!"PENDING".equals(booking.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only PENDING bookings can be confirmed");
        }

        if (booking.getCreatedAt() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Booking creation timestamp is missing; cannot confirm hold");
        }

        if (booking.getCreatedAt().plusMinutes(10).isBefore(java.time.LocalDateTime.now())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Booking hold has expired");
        }

        // Acquire the associated seat with Pessimistic Lock to serialize concurrent
        // confirmation/cancellation operations for this seat
        Seat seat = seatRepository.findByIdForUpdate(booking.getSeatId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Seat not found"));

        // Protect against double-selling: verify no other booking has already CONFIRMED
        // this seat
        if (bookingRepository.existsBySeatIdAndStatusInAndIdNot(booking.getSeatId(), List.of("CONFIRMED"),
                booking.getId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Seat is already confirmed by another booking");
        }

        booking.setStatus("CONFIRMED");
        return bookingRepository.save(booking);
    }

    @Transactional
    public Booking expireBooking(Integer bookingId) {
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Booking not found"));

        if (!"PENDING".equals(booking.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only PENDING bookings can be expired");
        }

        // If createdAt is present, enforce the 10-minute hold window.
        // If createdAt is null (legacy untimestamped booking), treat hold as expired so
        // it can reach terminal state.
        if (booking.getCreatedAt() != null
                && booking.getCreatedAt().plusMinutes(10).isAfter(java.time.LocalDateTime.now())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Booking hold period has not yet expired");
        }

        Seat seat = seatRepository.findByIdForUpdate(booking.getSeatId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Seat not found"));

        booking.setStatus("EXPIRED");

        // Check if another active booking (CONFIRMED or PENDING) still references this
        // seat
        boolean hasOtherActiveBooking = bookingRepository.existsBySeatIdAndStatusInAndIdNot(
                seat.getId(), ACTIVE_BOOKING_STATUSES, booking.getId());

        if (!hasOtherActiveBooking) {
            seat.setStatus("AVAILABLE");
            seatLockService.unlockSeat(seat.getId());
            seatRepository.save(seat);
        } else {
            log.warn("Seat ID {} has other active booking(s); not releasing seat upon expiry of booking ID {}",
                    seat.getId(), booking.getId());
        }

        return bookingRepository.save(booking);
    }

    @Transactional
    public Booking cancelBooking(Integer bookingId) {
        // Find the booking with Pessimistic Lock
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Booking not found"));

        // Only PENDING bookings can be cancelled
        if (!"PENDING".equals(booking.getStatus())) {
            if ("CANCELLED".equals(booking.getStatus())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Booking is already cancelled");
            }
            if ("CONFIRMED".equals(booking.getStatus())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Cannot cancel a confirmed booking");
            }
            if ("EXPIRED".equals(booking.getStatus())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Cannot cancel an expired booking");
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only PENDING bookings can be cancelled");
        }

        // Find the associated seat with Pessimistic Lock
        Seat seat = seatRepository.findByIdForUpdate(booking.getSeatId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Seat not found"));

        // Verify that the seat belongs to the booking's event
        if (!seat.getEventId().equals(booking.getEventId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Seat does not belong to this event");
        }

        // Change booking status to CANCELLED
        booking.setStatus("CANCELLED");

        // Check if another active booking (CONFIRMED or PENDING) still references this
        // seat
        boolean hasOtherActiveBooking = bookingRepository.existsBySeatIdAndStatusInAndIdNot(
                seat.getId(), ACTIVE_BOOKING_STATUSES, booking.getId());

        if (!hasOtherActiveBooking) {
            // Change seat status from BOOKED to AVAILABLE
            seat.setStatus("AVAILABLE");

            // Release the Redis lock for that seat
            seatLockService.unlockSeat(seat.getId());

            // Save the seat transactionally
            seatRepository.save(seat);
        } else {
            log.warn("Seat ID {} has other active booking(s); not releasing seat upon cancellation of booking ID {}",
                    seat.getId(), booking.getId());
        }

        return bookingRepository.save(booking);
    }
}
