package com.portfolio.marketdata.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import lombok.Data;

/**
 * Configuration properties for the Market Data API.
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "market-data.api")
public class MarketDataApiConfig {
    /**
     * Base URL for the market data API.
     */
    private String baseUrl;

    /**
     * Optional override for calendar APIs (prefer in-cluster market-data service).
     * When empty, falls back to {@link #baseUrl}.
     */
    private String calendarBaseUrl;

    /**
     * API path for OHLC data.
     */
    private String ohlcEndpoint;

    /**
     * API path for historical data.
     */
    private String historicalDataEndpoint;

    /**
     * API path for historical charts data.
     */
    private String historicalChartsEndpoint = "/v1/analysis/historical-charts";

    /**
     * API path for securities data.
     */
    private String securitiesEndpoint;

    /**
     * API path for NSE indices data.
     */
    private String nseIndicesEndpoint;

    /**
     * Live market open/closed status.
     */
    private String statusEndpoint = "/v1/market-calendar/status";

    /**
     * Session timings for a date.
     */
    private String timingsEndpoint = "/v1/market-calendar/timings";

    /**
     * Calendar HTTP timeout (ms). In-cluster status can exceed 200ms under load.
     */
    private int calendarTimeoutMs = 5000;

    /**
     * Connection timeout in milliseconds.
     */
    private int connectionTimeout = 10000;

    /**
     * Read timeout in milliseconds. Hist START_END often needs 5–15s+ under load;
     * 10s default caused Merged 0/N and live-as-period fallback on PROD.
     */
    private int readTimeout = 45000;

    /**
     * Maximum number of retry attempts.
     */
    private int maxRetryAttempts = 2;

    /**
     * Cash-equity instrument segment for hist/OHLC keys (Upstox / am-market).
     * Override via {@code MARKET_DATA_EQUITY_INSTRUMENT_PREFIX} — do not hardcode in callers.
     */
    private String equityInstrumentPrefix = "NSE_EQ";

    /**
     * Comma-separated segment prefixes that must not be rewritten to cash equity
     * (e.g. {@code NSE_FO,NSE_INDEX,BSE_EQ}).
     */
    private String passthroughInstrumentPrefixes = "NSE_FO,NSE_INDEX,BSE_EQ,BSE_FO,BSE_INDEX,MCX_FO";

    /**
     * In-process Caffeine TTL for prior-close <em>miss</em> markers (not Redis).
     * Short so weekend/API blips can retry without poisoning successful prior-close cache.
     */
    private int priorCloseMissTtlMinutes = 15;

    /** In-process Caffeine TTL (minutes) for historical chart responses. */
    private int chartCacheTtlMinutes = 3;

    /** Maximum entries in the in-process historical chart Caffeine cache. */
    private long chartCacheMaxSize = 5000;

    /** In-process Caffeine TTL (minutes) for 1D intraday API miss/timeout cooldowns. */
    private int intraday1DMissTtlMinutes = 2;

    /** Maximum entries in the 1D intraday miss cooldown cache. */
    private long intraday1DMissMaxSize = 2000;

    /** Timeout budget (ms) for 1D external historical-charts fallback so Mongo hits are never discarded. */
    private long intraday1DApiFallbackTimeoutMs = 4000L;

    /**
     * Batch fetch configuration.
     */
    private BatchConfig batch = new BatchConfig();

    @Data
    public static class BatchConfig {
        /**
         * Maximum symbols per single API batch call.
         * Default 150 limits the encoded Upstox instrument-key query length
         * while keeping normal books within one HTTP OHLC request.
         */
        private int chunkSize = 150;

        /**
         * When true: splits symbols into parallel CHUNK_SIZE batches.
         * When false: sends all symbols in one single batch.
         * Default: true (parallel batching).
         */
        private boolean parallelBatchingEnabled = true;

        /**
         * Max OHLC/historical chunks in flight at once.
         * Keeps Upstox fan-out bounded when a portfolio has 100+ holdings.
         */
        private int maxParallelChunks = 2;

        /**
         * Join budget for normal OHLC waves (ms). Batch OHLC calls for 50-150 symbols
         * can take several seconds when warming market-data caches; 800ms caused
         * Merged 0/N and missing live prices.
         */
        private long waveTimeoutMs = 10000L;

        /**
         * Join budget for SESSION_CLOSE OHLC waves (ms). Normal cash path keeps
         * a short join so overview stays snappy; heatmap after close must wait
         * for the bulk exchange quote.
         */
        private long sessionCloseWaveTimeoutMs = 15000L;
    }
}
