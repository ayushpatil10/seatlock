package com.seatlock.backend.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SeatLockServiceTest {

    @Mock
    private RedisTemplate<String, String> redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    private SeatLockService seatLockService;

    @BeforeEach
    void setUp() {
        seatLockService = new SeatLockService(redisTemplate);
    }

    @Test
    void acquireLock_success_storesUniqueUuidTokenWith10MinuteTtl() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("seat:lock:5"), anyString(), eq(10L), eq(TimeUnit.MINUTES)))
                .thenReturn(true);

        String token1 = seatLockService.acquireLock(5);
        String token2 = seatLockService.acquireLock(5);

        assertNotNull(token1);
        assertNotNull(token2);
        assertNotEquals(token1, token2, "Each lock acquisition must generate a unique ownership token");

        ArgumentCaptor<String> tokenCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOperations, times(2)).setIfAbsent(eq("seat:lock:5"), tokenCaptor.capture(), eq(10L), eq(TimeUnit.MINUTES));
        assertNotEquals("LOCKED", tokenCaptor.getAllValues().get(0));
    }

    @Test
    void acquireLock_alreadyLocked_returnsNull() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("seat:lock:5"), anyString(), eq(10L), eq(TimeUnit.MINUTES)))
                .thenReturn(false);

        assertNull(seatLockService.acquireLock(5));
    }

    @Test
    void releaseLock_matchingToken_executesAtomicScriptAndReturnsTrue() {
        when(redisTemplate.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), eq(List.of("seat:lock:5")), eq("owner-token")))
                .thenReturn(1L);

        assertTrue(seatLockService.releaseLock(5, "owner-token"));
        verify(redisTemplate, never()).delete(anyString());
    }

    @Test
    void releaseLock_staleToken_returnsFalse() {
        when(redisTemplate.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), eq(List.of("seat:lock:5")), eq("stale-token")))
                .thenReturn(0L);

        assertFalse(seatLockService.releaseLock(5, "stale-token"));
        verify(redisTemplate, never()).delete(anyString());
    }

    @Test
    void releaseLock_nullOrEmptyInputs_returnsFalseWithoutCallingRedis() {
        assertFalse(seatLockService.releaseLock(null, "token"));
        assertFalse(seatLockService.releaseLock(5, null));
        assertFalse(seatLockService.releaseLock(5, ""));
        verifyNoInteractions(redisTemplate);
    }

    @Test
    void lockSeat_preservesBooleanApi() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("seat:lock:9"), anyString(), eq(10L), eq(TimeUnit.MINUTES)))
                .thenReturn(true);

        assertTrue(seatLockService.lockSeat(9));
        verify(redisTemplate, never()).delete(anyString());
    }

    @Test
    void compareAndReplaceLock_matchingToken_executesAtomicScriptAndReturnsNewToken() {
        when(redisTemplate.execute(
                org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),
                eq(List.of("seat:lock:5")),
                eq("old-token"),
                anyString(),
                eq("600")))
                .thenReturn(1L);

        String newToken = seatLockService.compareAndReplaceLock(5, "old-token");

        assertNotNull(newToken);
        assertNotEquals("old-token", newToken);
    }

    @Test
    void compareAndReplaceLock_differentActiveToken_returnsNull() {
        when(redisTemplate.execute(
                org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),
                eq(List.of("seat:lock:5")),
                eq("old-token"),
                anyString(),
                eq("600")))
                .thenReturn(0L);

        assertNull(seatLockService.compareAndReplaceLock(5, "old-token"));
    }

    @Test
    void compareAndReplaceLock_nullOrEmptyInputs_returnsNullWithoutCallingRedis() {
        assertNull(seatLockService.compareAndReplaceLock(null, "old-token"));
        assertNull(seatLockService.compareAndReplaceLock(5, null));
        assertNull(seatLockService.compareAndReplaceLock(5, ""));
        verifyNoInteractions(redisTemplate);
    }
}
