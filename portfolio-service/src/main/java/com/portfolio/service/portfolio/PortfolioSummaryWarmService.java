package com.portfolio.service.portfolio;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.model.enums.PortfolioKind;
import com.am.common.amcommondata.service.PortfolioService;
import com.portfolio.model.TimeInterval;
import com.portfolio.redis.session.CashSessionClock;

import lombok.extern.slf4j.Slf4j;

/**
 * Keeps All + per-book summary Redis keys LIVE for UI defaults ({@code all} and
 * {@code 1D}).
 */
@Service
@Slf4j
public class PortfolioSummaryWarmService {

    private static final String ACTIVE_ZSET_SUFFIX = "warm:active-users";
    private static final String LOCK_SUFFIX = "warm:lock:";
    private static final Duration ACTIVE_TTL = Duration.ofHours(2);
    private static final Duration LOCK_TTL = Duration.ofSeconds(120);
    private static final long MARK_ACTIVE_DEBOUNCE_MS = 60_000L;
    private static final ThreadLocal<Boolean> IN_WARM = ThreadLocal.withInitial(() -> false);
    private final java.util.concurrent.ConcurrentHashMap<String, Long> lastMarkedActiveMs = new java.util.concurrent.ConcurrentHashMap<>();

    @Value("${REDIS_KEY_PREFIX:portfolio:}")
    private String redisKeyPrefix = "portfolio:";

    private String activeZSetKey() {
        String p = (redisKeyPrefix == null || redisKeyPrefix.isBlank()) ? "portfolio:" : redisKeyPrefix;
        return p + ACTIVE_ZSET_SUFFIX;
    }

    private String lockKey(String userId) {
        String p = (redisKeyPrefix == null || redisKeyPrefix.isBlank()) ? "portfolio:" : redisKeyPrefix;
        return p + LOCK_SUFFIX + userId;
    }

    /**
     * True while this thread is inside a warm fan-out (avoids recursive sibling
     * warm).
     */
    public boolean isWarming() {
        return Boolean.TRUE.equals(IN_WARM.get());
    }

    private final PortfolioOverviewService overviewService;
    private final PortfolioService portfolioService;
    private final StringRedisTemplate stringRedisTemplate;
    private final CashSessionClock cashSessionClock;

    @Value("${portfolio.summary.warm-enabled:true}")
    private boolean warmEnabled = true;

    public PortfolioSummaryWarmService(
            @Lazy PortfolioOverviewService overviewService,
            PortfolioService portfolioService,
            @org.springframework.lang.Nullable StringRedisTemplate stringRedisTemplate,
            @org.springframework.lang.Nullable CashSessionClock cashSessionClock) {
        this.overviewService = overviewService;
        this.portfolioService = portfolioService;
        this.stringRedisTemplate = stringRedisTemplate;
        this.cashSessionClock = cashSessionClock;
    }

    public void markActive(String userId) {
        if (userId == null || userId.isBlank() || stringRedisTemplate == null) {
            return;
        }
        long now = System.currentTimeMillis();
        Long prev = lastMarkedActiveMs.get(userId);
        if (prev != null && (now - prev) < MARK_ACTIVE_DEBOUNCE_MS) {
            return;
        }
        lastMarkedActiveMs.put(userId, now);
        try {
            long exp = now + ACTIVE_TTL.toMillis();
            stringRedisTemplate.opsForZSet().add(activeZSetKey(), userId, exp);
        } catch (Throwable e) {
            log.debug("[SummaryWarm] markActive skipped: {}", e.getMessage());
        }
    }

    @Async("taskExecutor")
    public void warmUserAsync(String userId) {
        warmUser(userId);
    }

    /**
     * After a request hits one key, warm the sibling interval + All/books in
     * background.
     */
    @Async("taskExecutor")
    public void warmSiblingsAsync(String userId, String portfolioId, TimeInterval hitInterval) {
        if (!warmEnabled || userId == null || userId.isBlank() || !isCashOpen() || isWarming()) {
            return;
        }
        if (!tryLock(userId + ":sibling")) {
            return;
        }
        markActive(userId);
        TimeInterval other = hitInterval == TimeInterval.ONE_DAY
                ? TimeInterval.OVERALL
                : TimeInterval.ONE_DAY;
        IN_WARM.set(true);
        try {
            // Only warm the sibling interval (plus All aggregate on single-book switch);
            // avoid 13-book fan-out storms on single-vCPU pods.
            if (portfolioId == null || portfolioId.isBlank() || portfolioId.startsWith("all:")) {
                String persona = (portfolioId != null && portfolioId.startsWith("all:")
                        && !"all:you".equals(portfolioId))
                                ? portfolioId.substring("all:".length())
                                : null;
                overviewService.overviewPortfolio(userId, other, persona);
            } else {
                overviewService.overviewPortfolio(userId, portfolioId, other);
                overviewService.overviewPortfolio(userId, TimeInterval.OVERALL, null);
            }
        } catch (Throwable e) {
            log.warn("[SummaryWarm] sibling warm failed user={}: {}", userId, e.getMessage());
        } finally {
            IN_WARM.remove();
            releaseLock(userId + ":sibling");
        }
    }

    public void warmUser(String userId) {
        if (!warmEnabled || userId == null || userId.isBlank() || !isCashOpen()) {
            return;
        }
        if (!tryLock(userId)) {
            return;
        }
        IN_WARM.set(true);
        try {
            markActive(userId);
            log.debug("[SummaryWarm] warming aggregates user={}", userId);
            overviewService.overviewPortfolio(userId, TimeInterval.OVERALL, null);
            overviewService.overviewPortfolio(userId, TimeInterval.ONE_DAY, null);
        } catch (Throwable e) {
            log.warn("[SummaryWarm] warm failed user={}: {}", userId, e.getMessage());
        } finally {
            IN_WARM.remove();
            releaseLock(userId);
        }
    }

    @Scheduled(fixedDelayString = "${portfolio.summary.warm-interval-ms:120000}")
    public void scheduledWarmActiveUsers() {
        if (!warmEnabled || !isCashOpen() || stringRedisTemplate == null) {
            return;
        }
        long now = System.currentTimeMillis();
        try {
            String zsetKey = activeZSetKey();
            stringRedisTemplate.opsForZSet().removeRangeByScore(zsetKey, 0, now);
            Set<String> users = stringRedisTemplate.opsForZSet().rangeByScore(zsetKey, now, Double.POSITIVE_INFINITY);
            if (users == null || users.isEmpty()) {
                return;
            }
            for (String userId : users) {
                warmUserAsync(userId);
            }
        } catch (Throwable e) {
            log.warn("[SummaryWarm] scheduled sweep failed: {}", e.getMessage());
        }
    }

    private List<String> brokerBookIds(String userId) {
        List<PortfolioModelV1> portfolios = portfolioService.getPortfoliosByUserId(userId);
        if (portfolios == null || portfolios.isEmpty()) {
            return List.of();
        }
        List<String> ids = new ArrayList<>();
        for (PortfolioModelV1 p : portfolios) {
            if (p == null || p.getId() == null || p.getPortfolioKind() == PortfolioKind.DELETED) {
                continue;
            }
            if (!PortfolioKind.isBroker(p.getPortfolioKind()) && !PortfolioKind.isDemo(p.getPortfolioKind())) {
                continue;
            }
            if (PortfolioKind.isDemo(p.getPortfolioKind())) {
                boolean hasReal = portfolios.stream().anyMatch(x -> x != null
                        && PortfolioKind.isRealBrokerBook(x.getPortfolioKind(), x.getBrokerType()));
                if (hasReal) {
                    continue;
                }
            }
            ids.add(p.getId().toString());
        }
        return ids;
    }

    private boolean tryLock(String userId) {
        if (stringRedisTemplate == null) {
            return localLock(userId);
        }
        try {
            Boolean ok = stringRedisTemplate.opsForValue()
                    .setIfAbsent(lockKey(userId), "1", LOCK_TTL);
            return Boolean.TRUE.equals(ok);
        } catch (Throwable e) {
            log.debug("[SummaryWarm] lock redis failed, local: {}", e.getMessage());
            return localLock(userId);
        }
    }

    private void releaseLock(String userId) {
        if (stringRedisTemplate != null) {
            try {
                stringRedisTemplate.delete(lockKey(userId));
            } catch (Throwable ignored) {
                // ignore
            }
        }
        localLocks.remove(userId);
    }

    private final java.util.concurrent.ConcurrentHashMap<String, AtomicBoolean> localLocks = new java.util.concurrent.ConcurrentHashMap<>();

    private boolean localLock(String userId) {
        AtomicBoolean flag = localLocks.computeIfAbsent(userId, k -> new AtomicBoolean(false));
        return flag.compareAndSet(false, true);
    }

    private boolean isCashOpen() {
        if (cashSessionClock == null) {
            return true;
        }
        try {
            return cashSessionClock.isCashOpen();
        } catch (Exception e) {
            return false;
        }
    }
}
