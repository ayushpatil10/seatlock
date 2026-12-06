package com.seatlock.backend.service;

import com.seatlock.backend.model.Booking;
import com.seatlock.backend.model.Seat;
import com.seatlock.backend.repository.BookingRepository;
import com.seatlock.backend.repository.EventRepository;
import com.seatlock.backend.repository.SeatRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Service
public class BookingService {

    private static final Logger log = LoggerFactory.getLogger(BookingService.class);
    private static final List<String> ACTIVE_BOOKING_STATUSES = SeatLockCoordinator.ACTIVE_BOOKING_STATUSES;

    private final BookingRepository bookingRepository;
    private final SeatRepository seatRepository;
    private final SeatLockService seatLockService;
    private final EventRepository eventRepository;
    private final TransactionTemplate transactionTemplate;

    @Autowired
    public BookingService(
            BookingRepository bookingRepository,
            SeatRepository seatRepository,
            SeatLockService seatLockService,
            EventRepository eventRepository,
            PlatformTransactionManager transactionManager) {
        this.bookingRepository = Objects.requireNonNull(bookingRepository, "bookingRepository must not be null");
        this.seatRepository = Objects.requireNonNull(seatRepository, "seatRepository must not be null");
        this.seatLockService = Objects.requireNonNull(seatLockService, "seatLockService must not be null");
        this.eventRepository = Objects.requireNonNull(eventRepository, "eventRepository must not be null");
        Objects.requireNonNull(transactionManager, "transactionManager must not be null");
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public Booking createBooking(Booking booking) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "createBooking() must not be invoked inside an active outer transaction");
        }

        if (booking == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Booking must not be null");
        }

        // 1. Idempotency Check Requirements
        if (booking.getIdempotencyKey() == null || booking.getIdempotencyKey().trim().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency key is required");
        }

        // Fast-path query executed OUTSIDE the write transaction so InnoDB REPEATABLE_READ
        // does not establish an MVCC read view before acquiring the pessimistic seat lock.
        Optional<Booking> existingBooking = bookingRepository
                .findByIdempotencyKey(booking.getIdempotencyKey());
        if (existingBooking.isPresent()) {
            return validateAndReturnExistingBooking(existingBooking.get(), booking);
        }

        return transactionTemplate.execute(status -> createBookingTransactional(booking));
    }

    private Booking createBookingTransactional(Booking booking) {
        // Acquire the seat row lock FIRST so any subsequent non-locking read in this
        // REPEATABLE_READ transaction establishes its snapshot after the lock holder commits.
        Seat seat = seatRepository.findByIdForUpdate(booking.getSeatId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Seat not found"));

        // 2. Double-check Idempotency after acquiring the DB lock.
        Optional<Booking> existingBooking = bookingRepository.findByIdempotencyKey(booking.getIdempotencyKey());
        if (existingBooking.isPresent()) {
            return validateAndReturnExistingBooking(existingBooking.get(), booking);
        }

        // Verify the event exists
        if (!eventRepository.existsById(booking.getEventId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Event not found");
        }

        // Verify the seat belongs to the requested event
        validateSeatBelongsToEvent(seat, booking.getEventId());

        // Check whether the seat is already booked
        if (!"AVAILABLE".equals(seat.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Seat is already booked");
        }

        // Attempt the Redis lock (reclaiming stale locks from terminated bookings if safe)
        String lockToken = SeatLockCoordinator.acquireOrReclaimLock(
                seatLockService, bookingRepository, booking.getSeatId(), null);
        if (lockToken == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Seat is already locked");
        }

        // Release the Redis lock on ANY rollback/commit failure, while retaining it on commit
        TransactionLockSynchronizer.registerRollbackRelease(seatLockService, booking.getSeatId(), lockToken);

        // Update seat status
        seat.setStatus("BOOKED");
        seat.setLockToken(null);
        seatRepository.save(seat);

        // Booking fields: id, seatId, eventId, status, createdAt, idempotencyKey, lockToken
        booking.setStatus("PENDING");
        booking.setLockToken(lockToken);

        try {
            return bookingRepository.saveAndFlush(booking);
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            // Transaction is marked for rollback; afterCompletion synchronization releases the Redis lock.
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Concurrent idempotency conflict detected", e);
        }
    }

    private Booking validateAndReturnExistingBooking(Booking existing, Booking incoming) {
        if (!Objects.equals(existing.getSeatId(), incoming.getSeatId())
                || !Objects.equals(existing.getEventId(), incoming.getEventId())) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Idempotency key already used for a different seat or event");
        }
        return existing;
    }

    private void validateSeatBelongsToEvent(Seat seat, Integer eventId) {
        if (!Objects.equals(seat.getEventId(), eventId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Seat does not belong to this event");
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

        validateSeatBelongsToEvent(seat, booking.getEventId());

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

        validateSeatBelongsToEvent(seat, booking.getEventId());

        booking.setStatus("EXPIRED");

        // Check if another active booking (CONFIRMED or PENDING) still references this
        // seat
        boolean hasOtherActiveBooking = bookingRepository.existsBySeatIdAndStatusInAndIdNot(
                seat.getId(), ACTIVE_BOOKING_STATUSES, booking.getId());

        if (!hasOtherActiveBooking) {
            seat.setStatus("AVAILABLE");
            seatRepository.save(seat);
            TransactionLockSynchronizer.registerAfterCommitRelease(
                    seatLockService, seat.getId(), booking.getLockToken());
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
        validateSeatBelongsToEvent(seat, booking.getEventId());

        // Change booking status to CANCELLED
        booking.setStatus("CANCELLED");

        // Check if another active booking (CONFIRMED or PENDING) still references this
        // seat
        boolean hasOtherActiveBooking = bookingRepository.existsBySeatIdAndStatusInAndIdNot(
                seat.getId(), ACTIVE_BOOKING_STATUSES, booking.getId());

        if (!hasOtherActiveBooking) {
            // Change seat status from BOOKED to AVAILABLE
            seat.setStatus("AVAILABLE");

            // Save the seat transactionally and release only this booking's lock token after DB commit
            seatRepository.save(seat);
            TransactionLockSynchronizer.registerAfterCommitRelease(
                    seatLockService, seat.getId(), booking.getLockToken());
        } else {
            log.warn("Seat ID {} has other active booking(s); not releasing seat upon cancellation of booking ID {}",
                    seat.getId(), booking.getId());
        }

        return bookingRepository.save(booking);
    }
}
