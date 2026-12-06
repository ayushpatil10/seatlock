package com.seatlock.backend.service;

import com.seatlock.backend.model.Seat;
import com.seatlock.backend.repository.BookingRepository;
import com.seatlock.backend.repository.EventRepository;
import com.seatlock.backend.repository.SeatRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Service
public class SeatService {

    public static final int MAX_ROWS = 52;
    public static final int MAX_SEATS_PER_ROW = 100;

    private final SeatRepository seatRepository;
    private final SeatLockService seatLockService;
    private final EventRepository eventRepository;
    private final BookingRepository bookingRepository;

    @Autowired
    public SeatService(
            SeatRepository seatRepository,
            SeatLockService seatLockService,
            EventRepository eventRepository,
            BookingRepository bookingRepository) {
        this.seatRepository = Objects.requireNonNull(seatRepository, "seatRepository must not be null");
        this.seatLockService = Objects.requireNonNull(seatLockService, "seatLockService must not be null");
        this.eventRepository = Objects.requireNonNull(eventRepository, "eventRepository must not be null");
        this.bookingRepository = Objects.requireNonNull(bookingRepository, "bookingRepository must not be null");
    }

    public List<Seat> getSeatsByEventId(Integer eventId) {
        if (eventId == null || eventId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "eventId must be a positive integer");
        }
        if (!eventRepository.existsById(eventId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Event not found with ID " + eventId);
        }
        return seatRepository.findByEventId(eventId);
    }

    public Seat getSeatById(Integer seatId) {
        if (seatId == null || seatId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "seatId must be a positive integer");
        }
        return seatRepository.findById(seatId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Seat not found with ID " + seatId));
    }

    @Transactional
    public Seat createSeat(Seat seat) {
        if (seat == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Seat must not be null");
        }
        if (seat.getEventId() == null || seat.getEventId() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "eventId must be a positive integer");
        }
        if (seat.getSeatNumber() == null || seat.getSeatNumber().trim().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "seatNumber must not be blank");
        }

        seat.setSeatNumber(seat.getSeatNumber().trim());

        if (!eventRepository.existsById(seat.getEventId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Event not found with ID " + seat.getEventId());
        }

        if (seatRepository.existsByEventIdAndSeatNumber(seat.getEventId(), seat.getSeatNumber())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Seat " + seat.getSeatNumber() + " already exists for event ID " + seat.getEventId());
        }

        if (seat.getStatus() == null || seat.getStatus().trim().isEmpty()) {
            seat.setStatus("AVAILABLE");
        }

        try {
            return seatRepository.saveAndFlush(seat);
        } catch (DataIntegrityViolationException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Seat " + seat.getSeatNumber() + " already exists for event ID " + seat.getEventId(), e);
        }
    }

    @Transactional
    public List<Seat> generateSeats(Integer eventId, int rows, int seatsPerRow) {
        if (eventId == null || eventId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "eventId must be a positive integer");
        }
        if (rows <= 0 || rows > MAX_ROWS) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "rows must be between 1 and " + MAX_ROWS);
        }
        if (seatsPerRow <= 0 || seatsPerRow > MAX_SEATS_PER_ROW) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "seatsPerRow must be between 1 and " + MAX_SEATS_PER_ROW);
        }
        if (!eventRepository.existsById(eventId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Event not found with ID " + eventId);
        }

        // Idempotency check: if seats already exist for this event, reject to prevent duplicates
        if (!seatRepository.findByEventId(eventId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Seats have already been generated for event ID " + eventId);
        }

        List<Seat> seats = new ArrayList<>(rows * seatsPerRow);
        for (int row = 0; row < rows; row++) {
            String rowLabel = formatRowLabel(row);
            for (int number = 1; number <= seatsPerRow; number++) {
                Seat seat = new Seat();
                seat.setEventId(eventId);
                seat.setSeatNumber(rowLabel + number);
                seat.setStatus("AVAILABLE");
                seats.add(seat);
            }
        }

        try {
            return seatRepository.saveAllAndFlush(seats);
        } catch (DataIntegrityViolationException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Concurrent seat generation conflict: seats already exist for event ID " + eventId, e);
        }
    }

    static String formatRowLabel(int rowIndex) {
        if (rowIndex < 0) {
            throw new IllegalArgumentException("rowIndex must be non-negative");
        }
        StringBuilder label = new StringBuilder();
        int index = rowIndex;
        while (index >= 0) {
            label.insert(0, (char) ('A' + (index % 26)));
            index = (index / 26) - 1;
        }
        return label.toString();
    }

    @Transactional
    public Seat lockSeat(Integer seatId) {
        if (seatId == null || seatId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "seatId must be a positive integer");
        }

        Seat seat = seatRepository.findByIdForUpdate(seatId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Seat not found with ID " + seatId));

        // Release an expired lock
        String expiredSeatToken = null;
        if ("LOCKED".equals(seat.getStatus())
                && seat.getLockedUntil() != null
                && seat.getLockedUntil().isBefore(java.time.LocalDateTime.now())) {
            expiredSeatToken = seat.getLockToken();
            seat.setStatus("AVAILABLE");
            seat.setLockedUntil(null);
            seat.setLockToken(null);
            seatRepository.saveAndFlush(seat);
        }

        // Check availability after releasing an expired lock
        if (!"AVAILABLE".equals(seat.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Seat is not available");
        }

        String lockToken = SeatLockCoordinator.acquireOrReclaimLock(
                seatLockService, bookingRepository, seatId, expiredSeatToken);

        if (lockToken == null) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Seat is currently being locked by another user"
            );
        }

        // Release the Redis lock if this transaction rolls back or fails on commit
        TransactionLockSynchronizer.registerRollbackRelease(seatLockService, seatId, lockToken);

        seat.setStatus("LOCKED");
        seat.setLockedUntil(
                java.time.LocalDateTime.now().plusMinutes(10)
        );
        seat.setLockToken(lockToken);

        return seatRepository.saveAndFlush(seat);
    }
}
