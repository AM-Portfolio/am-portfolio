package com.portfolio.service.resolver;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.model.asset.equity.EquityModel;
import com.portfolio.marketdata.client.MarketDataApiClient;
import com.portfolio.model.portfolio.HoldingInstrumentClassifier;
import com.portfolio.model.resolver.TradingSymbolResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.time.Duration;
import java.time.Instant;
import java.util.stream.Collectors;

/**
 * Normalizes equity symbols on any inbound portfolio payload before Mongo persist.
 *
 * <p>Industry-grade rule: the trading {@code symbol} must come from market-data
 * (ISIN → ticker, or COMPANY_NAME / SYMBOL search). Never invent tickers by
 * compacting broker display names ({@code PHYSICSWALLAH-EQ} → {@code PHYSICSWALLAH});
 * those break LTP. When ISIN is present and MD has no hit yet, keep/restore the
 * ISIN so heal can upgrade later for any future upload.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PortfolioEquitySymbolNormalizer {

    private static final int NAME_QUERY_CHUNK_SIZE = 40;
    private static final Duration NAME_QUERY_TIMEOUT = Duration.ofSeconds(5);

    private final TradingSymbolResolver tradingSymbolResolver;
    private final MarketDataApiClient marketDataApiClient;

    public void normalizePortfolio(PortfolioModelV1 portfolio) {
        if (portfolio == null || portfolio.getEquityModels() == null) {
            return;
        }
        normalizeEquities(portfolio.getEquityModels());
    }

    public void normalizeEquities(List<EquityModel> equities) {
        if (equities == null || equities.isEmpty()) {
            return;
        }

        List<String> isinsToResolve = equities.stream()
                .filter(e -> e != null)
                .map(this::extractIsin)
                .filter(isin -> isin != null && !isin.isBlank())
                .distinct()
                .collect(Collectors.toList());

        Map<String, String> resolvedByIsin = Map.of();
        if (!isinsToResolve.isEmpty()) {
            resolvedByIsin = tradingSymbolResolver.resolveTradingSymbols(isinsToResolve);
        }

        Instant started = Instant.now();
        List<String> names = new ArrayList<>();
        for (EquityModel equity : equities) {
            if (equity == null) continue;
            String isin = extractIsin(equity);
            if (isin != null && resolvedByIsin.containsKey(isin)) continue;
            String name = normalizedNameQuery(equity.getName());
            if (name != null) names.add(name);
        }
        Map<String, String> resolvedByName = resolveNames(names);

        for (EquityModel equity : equities) {
            if (equity == null) {
                continue;
            }
            applyResolvedSymbol(equity, resolvedByIsin, resolvedByName);
        }
        log.info("[PortfolioImport] equity normalization holdings={} isinQueries={} nameQueries={} elapsedMs={}",
                equities.size(), isinsToResolve.size(), resolvedByName.size(),
                Duration.between(started, Instant.now()).toMillis());
    }

    private String extractIsin(EquityModel e) {
        if (e.getIsin() != null && !e.getIsin().isBlank()) {
            return e.getIsin().trim().toUpperCase(Locale.ROOT);
        }
        if (TradingSymbolResolver.looksLikeIsin(e.getSymbol())) {
            return e.getSymbol().trim().toUpperCase(Locale.ROOT);
        }
        return null;
    }

    private void applyResolvedSymbol(EquityModel equity, Map<String, String> resolvedByIsin,
            Map<String, String> resolvedByName) {
        String isinKey = extractIsin(equity);

        if ((equity.getIsin() == null || equity.getIsin().isBlank())
                && TradingSymbolResolver.looksLikeIsin(equity.getSymbol())) {
            equity.setIsin(equity.getSymbol().trim().toUpperCase(Locale.ROOT));
            isinKey = equity.getIsin();
        }

        // 1) Authoritative: market-data ISIN → NSE ticker (PWL, VIKRAMSOLR, TATAGOLD, …).
        if (isinKey != null && resolvedByIsin.containsKey(isinKey)) {
            if (applyTicker(equity, resolvedByIsin.get(isinKey), isinKey)) {
                return;
            }
        }

        // 2) COMPANY_NAME via market-data only (never invented compact names).
        if (equity.getName() != null && !equity.getName().isBlank()) {
            String query = normalizedNameQuery(equity.getName());
            String byName = query == null ? null : resolvedByName.get(query.toUpperCase(Locale.ROOT));
            if (byName != null
                    && !HoldingInstrumentClassifier.isUnsafeNameToTickerMap(equity.getName(), byName)
                    && applyTicker(equity, byName, isinKey)) {
                return;
            }
        }

        // 3) No ISIN: SYMBOL search for broker aliases (IDEA → canonical ticker).
        if (isinKey == null) {
            String bySymbol = tradingSymbolResolver.resolveTradingSymbol(equity.getSymbol(), null);
            if (bySymbol != null
                    && !TradingSymbolResolver.looksLikeIsin(bySymbol)
                    && applyTicker(equity, bySymbol, null)) {
                return;
            }
            return;
        }

        // 4) ISIN present but MD miss: undo invented display tickers so heal retries.
        revertInventedDisplayTickerToIsin(equity, isinKey);

        // 5) Broker ETF / safe compressed unlisted (TATAGOLD, JIOPLATFORMS) from name.
        String suggested = HoldingInstrumentClassifier.suggestDisplayTickerFromName(equity.getName());
        if (suggested != null
                && !HoldingInstrumentClassifier.isUnsafeNameToTickerMap(equity.getName(), suggested)
                && applyTicker(equity, suggested, isinKey)) {
            return;
        }

        // 6) Scheme MF / unsafe AMC→equity maps (RECLTD on Motilal/Bandhan/…) must keep
        // ISIN as the mosaic/holdings key so distinct schemes never collapse.
        forceIsinBookKeyWhenRequired(equity, isinKey);
    }

    private void forceIsinBookKeyWhenRequired(EquityModel equity, String isinKey) {
        if (isinKey == null || isinKey.isBlank()) {
            return;
        }
        String sym = equity.getSymbol();
        // Already ISIN-shaped (unlisted / scheme): do not rewrite again.
        if (sym != null && TradingSymbolResolver.looksLikeIsin(sym)) {
            return;
        }
        if (HoldingInstrumentClassifier.mustKeepIsinBookKey(
                equity.getAssetClass(), sym, isinKey, equity.getName())) {
            log.info("Forced ISIN book key {} → {} (assetClass={})",
                    sym, isinKey, equity.getAssetClass());
            equity.setSymbol(isinKey);
        }
    }

    /**
     * @return true when symbol was set to a non-ISIN market ticker
     */
    private boolean applyTicker(EquityModel equity, String ticker, String isinKey) {
        if (ticker == null || ticker.isBlank()) {
            return false;
        }
        String clean = ticker.trim().toUpperCase(Locale.ROOT);
        if (TradingSymbolResolver.looksLikeIsin(clean)) {
            return false;
        }
        // Scheme MF / poisoned AMC→equity maps must keep ISIN as the book key.
        if (HoldingInstrumentClassifier.mustKeepIsinBookKey(
                equity.getAssetClass(), clean, isinKey, equity.getName())) {
            log.warn("Rejected scheme-MF ticker overwrite name={} ticker={} isin={}",
                    equity.getName(), clean, isinKey);
            return false;
        }
        if (HoldingInstrumentClassifier.isUnsafeNameToTickerMap(equity.getName(), clean)) {
            log.warn("Rejected unsafe resolved ticker name={} ticker={}", equity.getName(), clean);
            return false;
        }
        String before = equity.getSymbol();
        equity.setSymbol(clean);
        if (before == null || !before.equalsIgnoreCase(clean)) {
            log.info("Normalized equity symbol {} → {} (isin={})", before, clean, isinKey);
        }
        return true;
    }

    /**
     * Clears broker-name compact symbols (PHYSICSWALLAH, VIKRAMSOLAR, …) back to ISIN
     * so read-path heal can apply a real MD ticker once instruments exist.
     * Leaves real tickers (IDEA, PWL, …) untouched.
     */
    private void revertInventedDisplayTickerToIsin(EquityModel equity, String isinKey) {
        if (isinKey == null || equity.getName() == null || equity.getName().isBlank()) {
            return;
        }
        String sym = equity.getSymbol();
        if (sym == null || sym.isBlank() || TradingSymbolResolver.looksLikeIsin(sym)) {
            return;
        }
        String invented = HoldingInstrumentClassifier.suggestDisplayTickerFromName(equity.getName());
        if (invented == null || !invented.equalsIgnoreCase(sym.trim())) {
            return;
        }
        equity.setSymbol(isinKey);
        log.info("Reverted invented display ticker {} → ISIN {} until market-data resolves",
                invented, isinKey);
    }

    private String normalizedNameQuery(String name) {
        if (name == null || name.isBlank()) return null;
        String query = HoldingInstrumentClassifier.stripBrokerSeriesSuffix(name.trim());
        return query == null || query.isBlank() ? null : query;
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private Map<String, String> resolveNames(List<String> names) {
        if (marketDataApiClient == null || names == null || names.isEmpty()) return Map.of();
        List<String> unique = names.stream().distinct().toList();
        Map<String, String> resolved = new LinkedHashMap<>();
        for (int start = 0; start < unique.size(); start += NAME_QUERY_CHUNK_SIZE) {
            List<String> chunk = unique.subList(start, Math.min(start + NAME_QUERY_CHUNK_SIZE, unique.size()));
            try {
                Map response = marketDataApiClient
                        .resolveTickersByQueries(chunk, List.of("COMPANY_NAME"))
                        .block(NAME_QUERY_TIMEOUT);
                if (response == null) continue;
                for (String query : chunk) {
                    Object ticker = response.get(query.toUpperCase(Locale.ROOT));
                    if (ticker == null) {
                        for (Object key : response.keySet()) {
                            if (key != null && query.equalsIgnoreCase(String.valueOf(key))) {
                                ticker = response.get(key);
                                break;
                            }
                        }
                    }
                    if (ticker == null) continue;
                    String symbol = String.valueOf(ticker).trim().toUpperCase(Locale.ROOT);
                    if (!symbol.isBlank() && !TradingSymbolResolver.looksLikeIsin(symbol)) {
                        resolved.put(query.toUpperCase(Locale.ROOT), symbol);
                    }
                }
            } catch (Exception e) {
                log.warn("COMPANY_NAME batch lookup failed queryCount={} reason={}", chunk.size(), e.getClass().getSimpleName());
            }
        }
        return resolved;
    }

    /** True when any equity symbol changed after normalization (repair endpoints). */
    public boolean normalizePortfolioAndDetectChange(PortfolioModelV1 portfolio) {
        if (portfolio == null || portfolio.getEquityModels() == null) {
            return false;
        }
        Map<Integer, String> before = new HashMap<>();
        List<EquityModel> equities = portfolio.getEquityModels();
        for (int i = 0; i < equities.size(); i++) {
            EquityModel e = equities.get(i);
            before.put(i, e != null ? e.getSymbol() : null);
        }
        normalizeEquities(equities);
        for (int i = 0; i < equities.size(); i++) {
            EquityModel e = equities.get(i);
            String after = e != null ? e.getSymbol() : null;
            String b = before.get(i);
            if (b == null ? after != null : !b.equals(after)) {
                return true;
            }
        }
        return false;
    }
}
