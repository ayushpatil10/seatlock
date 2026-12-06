package com.seatlock.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TransactionLockSynchronizerTest {

    @Mock
    private SeatLockService seatLockService;

    @Test
    void registerRollbackRelease_withoutActiveTransaction_releasesLockDefensivelyAndThrowsIllegalStateException() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> TransactionLockSynchronizer.registerRollbackRelease(seatLockService, 11, "orphan-token"));

        assertTrue(ex.getMessage().contains("Active transaction required"));
        verify(seatLockService, times(1)).releaseLock(11, "orphan-token");
    }

    @Test
    void registerRollbackRelease_withoutActiveTransactionAndCleanupFails_preservesSuppressedException() {
        doThrow(new RuntimeException("Redis unreachable"))
                .when(seatLockService).releaseLock(12, "orphan-token-2");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> TransactionLockSynchronizer.registerRollbackRelease(seatLockService, 12, "orphan-token-2"));

        assertTrue(ex.getMessage().contains("Active transaction required"));
        assertEquals(1, ex.getSuppressed().length);
        assertEquals("Redis unreachable", ex.getSuppressed()[0].getMessage());
    }

    @Test
    void registerRollbackRelease_nullTokenOutsideTransaction_returnsWithoutCallingRedis() {
        assertDoesNotThrow(() -> TransactionLockSynchronizer.registerRollbackRelease(seatLockService, 13, null));
        verifyNoInteractions(seatLockService);
    }

    @Test
    void registerAfterCommitRelease_nullOrEmptyToken_neverCallsRedis() {
        NoOpTxManager txManager = new NoOpTxManager();
        TransactionTemplate template = new TransactionTemplate(txManager);

        template.executeWithoutResult(status -> {
            TransactionLockSynchronizer.registerAfterCommitRelease(seatLockService, 14, null);
            TransactionLockSynchronizer.registerAfterCommitRelease(seatLockService, 14, "");
        });

        verifyNoInteractions(seatLockService);
    }

    @Test
    void registerAfterCommitRelease_activeTransactionCommits_releasesOnlySpecifiedToken() {
        NoOpTxManager txManager = new NoOpTxManager();
        TransactionTemplate template = new TransactionTemplate(txManager);

        template.executeWithoutResult(status ->
                TransactionLockSynchronizer.registerAfterCommitRelease(seatLockService, 15, "owned-token-15"));

        verify(seatLockService, times(1)).releaseLock(15, "owned-token-15");
        verifyNoMoreInteractions(seatLockService);
    }

    @Test
    void registerAfterCommitRelease_activeTransactionRollsBack_doesNotReleaseToken() {
        NoOpTxManager txManager = new NoOpTxManager();
        TransactionTemplate template = new TransactionTemplate(txManager);

        template.executeWithoutResult(status -> {
            TransactionLockSynchronizer.registerAfterCommitRelease(seatLockService, 16, "owned-token-16");
            status.setRollbackOnly();
        });

        verifyNoInteractions(seatLockService);
    }

    private static final class NoOpTxManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }
}
