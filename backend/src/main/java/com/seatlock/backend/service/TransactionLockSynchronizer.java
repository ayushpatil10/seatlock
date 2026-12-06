package com.seatlock.backend.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

final class TransactionLockSynchronizer {

    private static final Logger log = LoggerFactory.getLogger(TransactionLockSynchronizer.class);

    private TransactionLockSynchronizer() {
    }

    /**
     * Releases the acquired Redis lock token only if the active Spring transaction fails to commit.
     */
    static void registerRollbackRelease(SeatLockService seatLockService, Integer seatId, String lockToken) {
        if (lockToken == null) {
            return;
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            IllegalStateException stateException = new IllegalStateException(
                    "Active transaction required to register Redis lock rollback release for seat ID " + seatId);
            try {
                seatLockService.releaseLock(seatId, lockToken);
            } catch (Exception cleanupEx) {
                log.error("Defensively failed to release Redis lock for seat ID {} outside an active transaction: {}",
                        seatId, cleanupEx.getMessage(), cleanupEx);
                stateException.addSuppressed(cleanupEx);
            }
            throw stateException;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            private boolean released = false;

            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED && !released) {
                    released = true;
                    try {
                        seatLockService.releaseLock(seatId, lockToken);
                    } catch (Exception ex) {
                        log.error("Failed to release Redis lock for seat ID {} after transaction failure (status={}): {}",
                                seatId, status, ex.getMessage(), ex);
                    }
                }
            }
        });
    }

    /**
     * Releases the caller-owned Redis lock token only after the active Spring transaction commits successfully.
     * Legacy records with a {@code null} or empty {@code lockToken} are ignored and never trigger unconditional deletion.
     */
    static void registerAfterCommitRelease(SeatLockService seatLockService, Integer seatId, String lockToken) {
        if (lockToken == null || lockToken.isEmpty()) {
            return;
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            // Unproxied fallback (e.g., plain unit tests without Spring AOP proxy)
            safeRelease(seatLockService, seatId, lockToken);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            private boolean released = false;

            @Override
            public void afterCommit() {
                if (!released) {
                    released = true;
                    safeRelease(seatLockService, seatId, lockToken);
                }
            }
        });
    }

    private static void safeRelease(SeatLockService seatLockService, Integer seatId, String lockToken) {
        try {
            seatLockService.releaseLock(seatId, lockToken);
        } catch (Exception ex) {
            log.error("Failed to release Redis lock token for seat ID {} after transaction commit: {}",
                    seatId, ex.getMessage(), ex);
        }
    }
}
