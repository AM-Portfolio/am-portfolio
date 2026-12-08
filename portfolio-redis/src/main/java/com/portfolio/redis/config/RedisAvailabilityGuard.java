package com.portfolio.redis.config;

import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisCommandTimeoutException;
import io.lettuce.core.RedisException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.PoolException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight template-level circuit breaker for Redis operations.
 * Trips on transient connection/timeout failures so HTTP request threads
 * fail-open in 0ms instead of stacking multi-second Lettuce timeouts.
 */
public final class RedisAvailabilityGuard {

    private static final Logger log = LoggerFactory.getLogger(RedisAvailabilityGuard.class);

    public static final long DEFAULT_COOLDOWN_MS = 30_000L;

    private final long cooldownMs;
    private volatile long openUntilMs;
    private final AtomicBoolean probing = new AtomicBoolean(false);

    public RedisAvailabilityGuard() {
        this(DEFAULT_COOLDOWN_MS);
    }

    public RedisAvailabilityGuard(long cooldownMs) {
        this.cooldownMs = cooldownMs > 0 ? cooldownMs : DEFAULT_COOLDOWN_MS;
    }

    /**
     * Returns true when a Redis call is permitted (circuit closed, or this thread
     * won the single half-open probe slot after cooldown).
     */
    public boolean allowCall() {
        long until = openUntilMs;
        if (until == 0L) {
            return true;
        }
        if (System.currentTimeMillis() < until) {
            return false;
        }
        return probing.compareAndSet(false, true);
    }

    public void onSuccess() {
        if (openUntilMs != 0L) {
            openUntilMs = 0L;
            log.info("Redis circuit closed after successful half-open probe");
        }
        probing.set(false);
    }

    public void onFailure(Throwable ex) {
        if (isTransientRedisFailure(ex)) {
            boolean newlyOpened = openUntilMs == 0L;
            openUntilMs = System.currentTimeMillis() + cooldownMs;
            probing.set(false);
            if (newlyOpened) {
                log.warn("Redis circuit opened for {}ms due to transient failure: {}",
                        cooldownMs, ex != null ? ex.getMessage() : "unknown");
            }
        } else {
            probing.set(false);
        }
    }

    public boolean isOpen() {
        long until = openUntilMs;
        return until != 0L && System.currentTimeMillis() < until;
    }

    public void reset() {
        openUntilMs = 0L;
        probing.set(false);
    }

    public static boolean isTransientRedisFailure(Throwable ex) {
        Throwable cur = ex;
        int depth = 0;
        while (cur != null && depth++ < 12) {
            if (cur instanceof RedisConnectionFailureException
                    || cur instanceof RedisCommandTimeoutException
                    || cur instanceof QueryTimeoutException
                    || cur instanceof PoolException
                    || cur instanceof ConnectException
                    || cur instanceof SocketTimeoutException
                    || cur instanceof TimeoutException
                    || (cur instanceof RedisException && !(cur instanceof RedisCommandExecutionException))) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }
}
