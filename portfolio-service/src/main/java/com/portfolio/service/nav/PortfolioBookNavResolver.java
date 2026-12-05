package com.portfolio.service.nav;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.model.asset.AssetModel;
import com.portfolio.model.TimeInterval;
import com.portfolio.model.portfolio.v1.PortfolioSummaryV1;
import com.portfolio.redis.service.PortfolioSummaryRedisService;
import com.portfolio.redis.session.CashSessionClock;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * One book NAV: sticky Redis summary → priced lines → stored totalValue.
 * Shared by accounts-hub rows and All-Portfolios X-Ray book weights.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PortfolioBookNavResolver {

    private final ObjectProvider<PortfolioSummaryRedisService> portfolioSummaryRedis;
    private final ObjectProvider<CashSessionClock> cashSessionClock;

    @Value("${portfolio.summary.cash-hours-ttl-seconds:90}")
    private int summaryCashHoursTtlSeconds;

    public java.util.Map<String, Double> resolveAll(java.util.List<PortfolioModelV1> portfolios) {
        java.util.Map<String, Double> out = new java.util.HashMap<>();
        if (portfolios == null || portfolios.isEmpty()) {
            return out;
        }
        java.util.Map<String, PortfolioSummaryV1> stickyByBook = new java.util.HashMap<>();
        PortfolioSummaryRedisService redis = portfolioSummaryRedis.getIfAvailable();
        if (redis != null) {
            String owner = portfolios.stream()
                    .filter(p -> p != null && p.getOwner() != null && !p.getOwner().isBlank())
                    .map(PortfolioModelV1::getOwner)
                    .findFirst()
                    .orElse(null);
            java.util.List<String> ids = portfolios.stream()
                    .filter(p -> p != null && p.getId() != null)
                    .map(p -> p.getId().toString())
                    .distinct()
                    .toList();
            if (owner != null && !ids.isEmpty()) {
                stickyByBook.putAll(redis.getLatestSummariesBatch(owner, TimeInterval.OVERALL, ids));
                java.util.List<String> missing = ids.stream()
                        .filter(id -> !stickyByBook.containsKey(id))
                        .toList();
                if (!missing.isEmpty()) {
                    stickyByBook.putAll(redis.getLatestSummariesBatch(owner, TimeInterval.ONE_DAY, missing));
                }
            }
        }
        boolean cashOpen = !stickyByBook.isEmpty() && isCashOpen();
        for (PortfolioModelV1 p : portfolios) {
            if (p == null || p.getId() == null) {
                continue;
            }
            String bookId = p.getId().toString();
            PortfolioSummaryV1 s = stickyByBook.get(bookId);
            if (s != null && s.getCurrentValue() != null && s.getCurrentValue() > 0
                    && (!cashOpen || isLiveSummaryFresh(s))) {
                out.put(bookId, s.getCurrentValue());
                continue;
            }
            double lines = sumCurrent(p);
            if (lines > 0) {
                out.put(bookId, lines);
            } else {
                out.put(bookId, p.getTotalValue() != null ? p.getTotalValue() : 0.0);
            }
        }
        return out;
    }

    public double resolve(PortfolioModelV1 portfolio) {
        Double sticky = stickySummaryNav(portfolio);
        if (sticky != null && sticky > 0) {
            return sticky;
        }
        double lines = sumCurrent(portfolio);
        if (lines > 0) {
            return lines;
        }
        return portfolio != null && portfolio.getTotalValue() != null
                ? portfolio.getTotalValue()
                : 0.0;
    }

    private Double stickySummaryNav(PortfolioModelV1 portfolio) {
        if (portfolio == null || portfolio.getId() == null) {
            return null;
        }
        PortfolioSummaryRedisService redis = portfolioSummaryRedis.getIfAvailable();
        if (redis == null) {
            return null;
        }
        String owner = portfolio.getOwner();
        if (owner == null || owner.isBlank()) {
            return null;
        }
        String bookId = portfolio.getId().toString();
        try {
            Optional<PortfolioSummaryV1> cached = redis.getLatestSummary(owner, TimeInterval.OVERALL, bookId);
            if (cached.isEmpty()) {
                cached = redis.getLatestSummary(owner, TimeInterval.ONE_DAY, bookId);
            }
            if (cached.isEmpty() || cached.get().getCurrentValue() == null) {
                return null;
            }
            PortfolioSummaryV1 summary = cached.get();
            if (isCashOpen() && !isLiveSummaryFresh(summary)) {
                return null;
            }
            double nav = summary.getCurrentValue();
            return nav > 0 ? nav : null;
        } catch (Exception e) {
            log.debug("Sticky book NAV skipped: {}", e.getMessage());
            return null;
        }
    }

    private boolean isCashOpen() {
        CashSessionClock clock = cashSessionClock.getIfAvailable();
        if (clock == null) {
            return true;
        }
        try {
            return clock.isCashOpen();
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isLiveSummaryFresh(PortfolioSummaryV1 summary) {
        if (summary == null || summary.getLastUpdated() == null) {
            return false;
        }
        if (summary.getCurrentValue() == null || summary.getCurrentValue() <= 0) {
            return false;
        }
        int ttl = Math.max(summaryCashHoursTtlSeconds, 300);
        long age = ageSeconds(summary.getLastUpdated());
        return age >= 0 && age <= ttl;
    }

    private static long ageSeconds(LocalDateTime lastUpdated) {
        Instant now = Instant.now();
        long ageIst = Duration.between(lastUpdated.atZone(ZoneId.of("Asia/Kolkata")).toInstant(), now).getSeconds();
        if (ageIst >= 0 && ageIst < Duration.ofDays(2).getSeconds()) {
            return ageIst;
        }
        return Duration.between(lastUpdated.toInstant(ZoneOffset.UTC), now).getSeconds();
    }

    static double sumCurrent(PortfolioModelV1 p) {
        if (p == null) {
            return 0.0;
        }
        return assetStream(p)
                .map(AssetModel::getCurrentValue)
                .filter(Objects::nonNull)
                .mapToDouble(Double::doubleValue)
                .sum();
    }

    private static Stream<AssetModel> assetStream(PortfolioModelV1 p) {
        if (p == null) {
            return Stream.empty();
        }
        return Stream.of(
                p.getEquityModels(),
                p.getMutualFunds(),
                p.getBonds(),
                p.getCommodities(),
                p.getCash(),
                p.getNpsModels())
                .filter(list -> list != null)
                .flatMap(list -> list.stream().map(asset -> (AssetModel) asset))
                .filter(Objects::nonNull);
    }
}
