package com.portfolio.marketdata.service;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import com.portfolio.model.market.MarketData;
import com.portfolio.redis.session.CashSessionClock;

import lombok.extern.slf4j.Slf4j;

/**
 * Quote entry for summary / holdings / heatmap / movers.
 * Cash open → Redis/L1 first ({@link QuoteFreshness#NORMAL}).
 * Cash closed → Mongo first via NORMAL (skipHistRepair) so pages do not block on
 * bulk SESSION_CLOSE OHLC; day% still uses gated Mongo previousClose.
 */
@Service
@Slf4j
public class SessionQuoteService {

    private final MarketDataService marketDataService;
    private final ObjectProvider<CashSessionClock> cashSessionClock;

    public SessionQuoteService(
            MarketDataService marketDataService,
            @Nullable ObjectProvider<CashSessionClock> cashSessionClock) {
        this.marketDataService = marketDataService;
        this.cashSessionClock = cashSessionClock;
    }

    public Map<String, MarketData> getQuotes(List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) {
            return Collections.emptyMap();
        }
        boolean cashOpen = isCashOpen();
        // After hours: Mongo-first NORMAL + skip hist-repair (2s) keeps holdings/summary under CF timeout.
        // SESSION_CLOSE (OHLC-first) stays available via MarketDataService for explicit heatmap callers.
        QuoteFreshness freshness = QuoteFreshness.NORMAL;
        boolean skipHistRepair = !cashOpen;
        log.debug("[SessionQuote] freshness={} skipHistRepair={} cashOpen={} symbols={}",
                freshness, skipHistRepair, cashOpen, symbols.size());
        return marketDataService.getMarketData(symbols, skipHistRepair, freshness);
    }

    public QuoteFreshness activeFreshness() {
        return QuoteFreshness.NORMAL;
    }

    private boolean isCashOpen() {
        CashSessionClock clock = cashSessionClock != null ? cashSessionClock.getIfAvailable() : null;
        if (clock != null) {
            return clock.isCashOpen();
        }
        return com.portfolio.redis.service.PortfolioMarketDataRedisService.isCashMarketHours(
                java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Kolkata")));
    }
}
