package com.portfolio.redis.service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import com.portfolio.model.imports.PortfolioImportStatus;

import lombok.extern.slf4j.Slf4j;

/** Redis-backed, idempotent progress for document import fan-out events. */
@Service
@Slf4j
public class PortfolioImportProgressRedisService {

    private static final DefaultRedisScript<Long> RECORD_EVENT = new DefaultRedisScript<>("""
            local owner = redis.call('HGET', KEYS[1], 'userId')
            if owner and owner ~= ARGV[1] then return -1 end
            redis.call('HSETNX', KEYS[1], 'userId', ARGV[1])
            redis.call('HSET', KEYS[1], 'importId', ARGV[2], 'expectedPortfolios', ARGV[4], 'requiresCas', ARGV[5])
            local added = redis.call('SADD', KEYS[2], ARGV[3])
            if added == 1 and ARGV[6] == 'PORTFOLIO' then
              redis.call('HINCRBY', KEYS[1], 'completedPortfolios', 1)
              redis.call('HINCRBY', KEYS[1], 'holdingsCount', ARGV[7])
            end
            if ARGV[6] == 'CAS' then redis.call('HSET', KEYS[1], 'casDocumentReady', 'true') end
            local completed = tonumber(redis.call('HGET', KEYS[1], 'completedPortfolios') or '0')
            local expected = tonumber(redis.call('HGET', KEYS[1], 'expectedPortfolios') or '0')
            local requiresCas = redis.call('HGET', KEYS[1], 'requiresCas') == 'true'
            local casReady = redis.call('HGET', KEYS[1], 'casDocumentReady') == 'true'
            local ready = expected > 0 and completed >= expected and (not requiresCas or casReady)
            redis.call('HSET', KEYS[1], 'status', ready and 'READY' or 'PROCESSING',
              'stage', ready and 'HOLDINGS_READY' or 'SAVING_PORTFOLIOS', 'updatedAt', ARGV[8])
            redis.call('EXPIRE', KEYS[1], ARGV[9])
            redis.call('EXPIRE', KEYS[2], ARGV[9])
            return completed
            """, Long.class);

    @Value("${REDIS_KEY_PREFIX:portfolio:}")
    private String redisKeyPrefix;

    @Value("${app.import.progress.ttl-hours:24}")
    private int ttlHours;

    private final StringRedisTemplate redis;
    private record ImportOwner(String userId, String importId) {}
    private final Map<ImportOwner, CompletableFuture<Void>> waiters = new ConcurrentHashMap<>();
    private final Map<ImportOwner, CopyOnWriteArrayList<Consumer<PortfolioImportStatus>>> subscribers = new ConcurrentHashMap<>();

    @Autowired
    public PortfolioImportProgressRedisService(@Nullable RedisConnectionFactory factory) {
        // Progress is job state. Cache flags and fail-open circuit breakers must not swallow writes.
        this(factory == null ? null : new StringRedisTemplate(factory));
    }

    PortfolioImportProgressRedisService(@Nullable StringRedisTemplate redis) {
        this.redis = redis;
    }

    public static class ProgressWriteException extends RuntimeException {
        private ProgressWriteException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public void recordPortfolioSaved(String importId, String userId, String eventId,
            int expectedPortfolios, int holdingsCount, boolean requiresCas) {
        record(importId, userId, eventId, expectedPortfolios, requiresCas, "PORTFOLIO", holdingsCount);
    }

    public void recordCasDocumentSaved(String importId, String userId, String eventId,
            int expectedPortfolios, boolean requiresCas) {
        record(importId, userId, eventId, expectedPortfolios, requiresCas, "CAS", 0);
    }

    private void record(String importId, String userId, String eventId, int expectedPortfolios,
            boolean requiresCas, String type, int holdingsCount) {
        if (blank(importId) || blank(userId) || blank(eventId) || expectedPortfolios <= 0) return;
        if (redis == null) throw new ProgressWriteException("Import progress store not configured", null);
        String jobKey = jobKey(importId);
        String eventKey = jobKey + ":events";
        try {
            Long completed = redis.execute(RECORD_EVENT, List.of(jobKey, eventKey),
                    userId, importId, eventId, String.valueOf(expectedPortfolios),
                    String.valueOf(requiresCas), type, String.valueOf(Math.max(0, holdingsCount)),
                    Instant.now().toString(), String.valueOf(Duration.ofHours(Math.max(1, ttlHours)).toSeconds()));
            if (completed == null) {
                throw new IllegalStateException("Import progress script returned no result");
            }
            if (completed < 0) {
                log.warn("[PortfolioImport] owner mismatch while recording event importId={}", importId);
            } else {
                log.info("[PortfolioImport] recorded importId={} eventType={} completed={} expected={}",
                        importId, type, completed, expectedPortfolios);
                var key = new ImportOwner(userId, importId);
                var waiter = waiters.get(key);
                if (waiter != null) waiter.complete(null);
                var listeners = subscribers.get(key);
                if (listeners != null && !listeners.isEmpty()) {
                    get(importId, userId).ifPresent(status -> {
                        for (Consumer<PortfolioImportStatus> listener : listeners) {
                            try {
                                listener.accept(status);
                            } catch (Exception ignored) {
                            }
                        }
                    });
                }
            }
        } catch (Exception e) {
            // Throw so Kafka does not acknowledge an event whose visible progress was lost.
            log.error("[PortfolioImport] progress write failed importId={}", importId, e);
            throw new ProgressWriteException("Import progress write failed", e);
        }
    }

    public Optional<PortfolioImportStatus> get(String importId, String ownerId) {
        if (!usable() || blank(importId) || blank(ownerId)) return Optional.empty();
        try {
            Map<Object, Object> raw = redis.opsForHash().entries(jobKey(importId));
            if (raw == null || raw.isEmpty() || !ownerId.equals(raw.get("userId"))) return Optional.empty();
            return Optional.of(PortfolioImportStatus.builder()
                    .importId(String.valueOf(raw.get("importId")))
                    .status(String.valueOf(raw.getOrDefault("status", "PROCESSING")))
                    .stage(String.valueOf(raw.getOrDefault("stage", "SAVING_PORTFOLIOS")))
                    .completedPortfolios(integer(raw.get("completedPortfolios")))
                    .expectedPortfolios(integer(raw.get("expectedPortfolios")))
                    .holdingsCount(integer(raw.get("holdingsCount")))
                    .casDocumentReady(Boolean.parseBoolean(String.valueOf(raw.get("casDocumentReady"))))
                    .updatedAt(parseInstant(raw.get("updatedAt")))
                    .build());
        } catch (Exception e) {
            log.warn("[PortfolioImport] status lookup failed importId={}", importId, e);
            return Optional.empty();
        }
    }

    /** Wake callers on a local write. The timeout covers other replicas and reconnects. */
    public CompletableFuture<Void> waitForChange(String importId, String userId) {
        if (waiters.size() >= 1024) {
            return CompletableFuture.completedFuture(null);
        }
        var key = new ImportOwner(userId, importId);
        var future = waiters.computeIfAbsent(key, ignored ->
                new CompletableFuture<Void>().completeOnTimeout(null, 12, TimeUnit.SECONDS));
        future.whenComplete((result, error) -> waiters.remove(key, future));
        if (get(importId, userId).filter(status -> "READY".equals(status.getStatus())).isPresent()) {
            future.complete(null);
        }
        return future;
    }

    /** Subscribe to local progress updates for an import owned by {@code userId}. */
    public Runnable subscribe(String importId, String userId, Consumer<PortfolioImportStatus> listener) {
        if (blank(importId) || blank(userId) || listener == null || subscribers.size() >= 1024) {
            return () -> {};
        }
        var key = new ImportOwner(userId, importId);
        var list = subscribers.computeIfAbsent(key, ignored -> new CopyOnWriteArrayList<>());
        list.add(listener);
        return () -> {
            list.remove(listener);
            if (list.isEmpty()) {
                subscribers.remove(key, list);
            }
        };
    }

    private String jobKey(String importId) { return prefix() + "import:job:" + importId; }
    private String prefix() { return redisKeyPrefix == null || redisKeyPrefix.isBlank() ? "portfolio:" : redisKeyPrefix; }
    private boolean usable() { return redis != null; }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static int integer(Object value) {
        try { return Integer.parseInt(String.valueOf(value)); } catch (Exception ignored) { return 0; }
    }
    private static Instant parseInstant(Object value) {
        try { return value == null ? null : Instant.parse(String.valueOf(value)); } catch (Exception ignored) { return null; }
    }
}
