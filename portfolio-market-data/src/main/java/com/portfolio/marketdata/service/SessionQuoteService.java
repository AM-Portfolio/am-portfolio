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
 * Single quote entry for summary / holdings / heatmap / movers.
 * Cash open → {@link QuoteFreshness#NORMAL}; cash closed → {@link QuoteFreshness#SESSION_CLOSE}.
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
        QuoteFreshness freshness = isCashOpen() ? QuoteFreshness.NORMAL : QuoteFreshness.SESSION_CLOSE;
        log.debug("[SessionQuote] freshness={} symbols={}", freshness, symbols.size());
        return marketDataService.getMarketData(symbols, freshness);
    }

    public QuoteFreshness activeFreshness() {
        return isCashOpen() ? QuoteFreshness.NORMAL : QuoteFreshness.SESSION_CLOSE;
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
