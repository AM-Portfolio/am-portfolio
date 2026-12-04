package com.portfolio.marketdata.client;

import java.time.Duration;
import java.time.LocalDate;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.portfolio.marketdata.config.MarketDataApiConfig;
import com.portfolio.marketdata.model.calendar.MarketCalendarStatus;
import com.portfolio.marketdata.model.calendar.MarketSessionTiming;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Thin client for market-data calendar APIs. Uses the shared WebClient.Builder,
 * a tight timeout, and in-memory L1 caches so status/timings cannot stall
 * request or Kafka threads.
 */
@Slf4j
@Component
public class MarketCalendarClient {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofMillis(1000);
    private static final long MAX_CALENDAR_TIMEOUT_MS = 1500L;

    private final WebClient webClient;
    private final MarketDataApiConfig config;
    private final Duration timeout;
    private final Cache<String, MarketCalendarStatus> statusL1 = Caffeine.newBuilder()
            .expireAfterWrite(45, TimeUnit.SECONDS)
            .maximumSize(32)
            .build();
    private final Cache<String, MarketSessionTiming> timingsL1 = Caffeine.newBuilder()
            .expireAfterWrite(24, TimeUnit.HOURS)
            .maximumSize(512)
            .build();

    public MarketCalendarClient(WebClient.Builder webClientBuilder, MarketDataApiConfig config) {
        this.config = config;
        long configuredMs = config.getCalendarTimeoutMs() > 0 ? config.getCalendarTimeoutMs() : 1000L;
        this.timeout = Duration.ofMillis(Math.max(100L, Math.min(configuredMs, MAX_CALENDAR_TIMEOUT_MS)));
        String calendarBase = (config.getCalendarBaseUrl() != null && !config.getCalendarBaseUrl().isBlank())
                ? config.getCalendarBaseUrl().trim()
                : config.getBaseUrl();
        WebClient.Builder builder = webClientBuilder != null ? webClientBuilder.clone() : WebClient.builder();
        this.webClient = builder
                .baseUrl(calendarBase)
                .build();
        log.info("[MarketCalendar] client baseUrl={} timeoutMs={}", calendarBase, this.timeout.toMillis());
    }

    public Mono<MarketCalendarStatus> getStatus(String exchange) {
        String key = exchange != null ? exchange.trim().toUpperCase() : "NSE";
        MarketCalendarStatus cached = statusL1.getIfPresent(key);
        if (cached != null) {
            return Mono.just(cached);
        }
        String path = config.getStatusEndpoint();
        return webClient.get()
                .uri(uriBuilder -> uriBuilder.path(path).queryParam("exchange", exchange).build())
                .retrieve()
                .bodyToMono(MarketCalendarStatus.class)
                .timeout(timeout)
                .doOnNext(res -> {
                    if (res != null) {
                        statusL1.put(key, res);
                    }
                })
                .doOnError(e -> log.warn("[MarketCalendar] status failed exchange={}: {}", exchange, e.getMessage()));
    }

    public Mono<MarketSessionTiming> getTimings(String exchange, LocalDate date) {
        String key = (exchange != null ? exchange.trim().toUpperCase() : "NSE") + ":" + date;
        MarketSessionTiming cached = timingsL1.getIfPresent(key);
        if (cached != null) {
            return Mono.just(cached);
        }
        String path = config.getTimingsEndpoint();
        return webClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path(path)
                        .queryParam("exchange", exchange)
                        .queryParam("date", date.toString())
                        .build())
                .retrieve()
                .bodyToMono(MarketSessionTiming.class)
                .timeout(timeout)
                .doOnNext(res -> {
                    if (res != null) {
                        timingsL1.put(key, res);
                    }
                })
                .doOnError(e -> log.warn("[MarketCalendar] timings failed exchange={} date={}: {}",
                        exchange, date, e.getMessage()));
    }

    Duration timeout() {
        return timeout != null ? timeout : DEFAULT_TIMEOUT;
    }
}
