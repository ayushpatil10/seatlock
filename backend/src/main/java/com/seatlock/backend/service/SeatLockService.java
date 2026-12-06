package com.seatlock.backend.service;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
public class SeatLockService {

    private static final String LOCK_KEY_PREFIX = "seat:lock:";
    private static final long LOCK_TTL_MINUTES = 10L;
    private static final long LOCK_TTL_SECONDS = LOCK_TTL_MINUTES * 60L;

    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then " +
            "return redis.call('del', KEYS[1]) " +
            "else " +
            "return 0 " +
            "end",
            Long.class
    );

    private static final DefaultRedisScript<Long> COMPARE_AND_REPLACE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "local current = redis.call('get', KEYS[1]) " +
            "if (not current) or (current == ARGV[1]) then " +
            "redis.call('set', KEYS[1], ARGV[2], 'EX', tonumber(ARGV[3])) " +
            "return 1 " +
            "else " +
            "return 0 " +
            "end",
            Long.class
    );

    private final RedisTemplate<String, String> redisTemplate;

    public SeatLockService(RedisTemplate<String, String> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * Acquires a seat lock using a unique ownership token and returns the token if acquired,
     * or {@code null} if the seat is already locked.
     */
    public String acquireLock(Integer seatId) {
        String key = lockKey(seatId);
        String token = UUID.randomUUID().toString();

        Boolean locked = redisTemplate.opsForValue()
                .setIfAbsent(key, token, LOCK_TTL_MINUTES, TimeUnit.MINUTES);

        return Boolean.TRUE.equals(locked) ? token : null;
    }

    /**
     * Atomically releases the Redis lock only if the current value matches {@code expectedToken}.
     *
     * @return {@code true} if the lock was owned by {@code expectedToken} and deleted; {@code false} otherwise
     */
    public boolean releaseLock(Integer seatId, String expectedToken) {
        if (seatId == null || expectedToken == null || expectedToken.isEmpty()) {
            return false;
        }
        String key = lockKey(seatId);
        Long deleted = redisTemplate.execute(RELEASE_LOCK_SCRIPT, List.of(key), expectedToken);
        return Long.valueOf(1L).equals(deleted);
    }

    /**
     * Reads the current ownership token stored for {@code seatId}, or {@code null} if unlocked.
     */
    public String getLockToken(Integer seatId) {
        if (seatId == null) {
            return null;
        }
        return redisTemplate.opsForValue().get(lockKey(seatId));
    }

    /**
     * Atomically replaces an obsolete lock held by {@code expectedOldToken} (or sets the lock
     * if {@code expectedOldToken} expired or was just released) with a fresh ownership token.
     *
     * @return the newly installed ownership token, or {@code null} if a different active token owns the key
     */
    public String compareAndReplaceLock(Integer seatId, String expectedOldToken) {
        if (seatId == null || expectedOldToken == null || expectedOldToken.isEmpty()) {
            return null;
        }
        String key = lockKey(seatId);
        String newToken = UUID.randomUUID().toString();
        Long replaced = redisTemplate.execute(
                COMPARE_AND_REPLACE_LOCK_SCRIPT,
                List.of(key),
                expectedOldToken,
                newToken,
                String.valueOf(LOCK_TTL_SECONDS)
        );
        return Long.valueOf(1L).equals(replaced) ? newToken : null;
    }

    /**
     * Preserved boolean lock API backed by unique lock tokens.
     */
    public boolean lockSeat(Integer seatId) {
        return acquireLock(seatId) != null;
    }

    static String lockKey(Integer seatId) {
        return LOCK_KEY_PREFIX + seatId;
    }
}
