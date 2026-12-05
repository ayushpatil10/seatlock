package com.seatlock.backend.service;

import com.seatlock.backend.repository.BookingRepository;

import java.util.List;

final class SeatLockCoordinator {

    static final List<String> ACTIVE_BOOKING_STATUSES = List.of("CONFIRMED", "PENDING");
    static final List<String> TERMINATED_BOOKING_STATUSES = List.of("CANCELLED", "EXPIRED");

    private SeatLockCoordinator() {
    }

    /**
     * Attempts to acquire a Redis seat lock, and—only while the caller holds the MySQL pessimistic
     * row lock on the seat and has confirmed the seat has no active bookings—reclaims an obsolete
     * Redis token belonging to an already-terminated booking or expired seat lock.
     */
    static String acquireOrReclaimLock(
            SeatLockService seatLockService,
            BookingRepository bookingRepository,
            Integer seatId,
            String expiredSeatToken) {
        String lockToken = seatLockService.acquireLock(seatId);
        if (lockToken != null) {
            return lockToken;
        }

        if (bookingRepository.existsBySeatIdAndStatusIn(seatId, ACTIVE_BOOKING_STATUSES)) {
            return null;
        }

        String currentRedisToken = seatLockService.getLockToken(seatId);
        if (currentRedisToken == null || currentRedisToken.isEmpty()) {
            return seatLockService.acquireLock(seatId);
        }

        boolean reclaimableExpiredSeatToken = expiredSeatToken != null && expiredSeatToken.equals(currentRedisToken);
        boolean reclaimableTerminatedBookingToken = bookingRepository.existsBySeatIdAndLockTokenAndStatusIn(
                seatId, currentRedisToken, TERMINATED_BOOKING_STATUSES);

        if (reclaimableExpiredSeatToken || reclaimableTerminatedBookingToken) {
            return seatLockService.compareAndReplaceLock(seatId, currentRedisToken);
        }
        return null;
    }
}
