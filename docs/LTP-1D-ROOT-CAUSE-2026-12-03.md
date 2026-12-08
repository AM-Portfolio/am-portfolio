# LTP / 1D% root-cause report (2026-12-03)

Branch: `hotfix/ltp-1d-percent-truth` (from `origin/develop` @ PR #120)

## Executive verdict

**LTP is mostly correct. 1D% is wrong because portfolio uses a stale `previousClose`.**

Same symbol, same moment on am-dev:

| Source | LTP | previousClose | 1D change | 1D % |
|--------|-----|---------------|-----------|------|
| Market `GET /market/v1/market-data/live-ltp?symbols=RELIANCE` (Equity Insider header) | **1335.7** | **1349.1** | **-13.4** | **-0.99%** |
| Portfolio advanced heatmap/movers | **1335.7** | **1373.9** | **-38.2** | **-2.78%** |
| Holdings UI (screenshot) | ~1338 | implied **~1373.9** | | **-2.61%** |

Check: `(1338 - 1373.9) / 1373.9 ≈ -2.61%` matches Holdings exactly.  
Check: `(1335.7 - 1349.1) / 1349.1 ≈ -0.99%` matches Equity Insider / Google-style day move.

So the bug is **not** the day-% formula in `PortfolioCalculator`. The formula is correct:

`1D% = (LTP - previousClose) / previousClose * 100`

The **baseline `previousClose` fed into portfolio is wrong** (1373.9 instead of 1349.1).

---

## What the screenshots show

### 1) Equity Insider (am-dev market)

- Header: LTP 1335.70, −₹13.40 (−0.99%) Live → uses market `live-ltp` (correct day baseline 1349.1).
- Performance chart tooltip `1349.10 −12.33%`: chart **default timeframe is 1Y** (`TimeFrame.oneYear` in `equity_insider_chart.dart`). That % is **not** 1D. The 1349.10 value equals today’s authentic prior close and can appear on the series/tooltip without meaning “live LTP”.

### 2) Holdings (localhost portfolio)

- RELIANCE LTP ~1338, 1D% −2.61% → same wrong baseline (~1373.9).
- “As of …” stamp comes from quote `timestamp` / session freshness, not from recalculating Google’s day %.

---

## Data-plane evidence (am-dev runtime)

### Market data producer (healthy)

`am-market-data-dev` logs show continuous:

- WebSocket quotes → `EQUITY_PRICE_UPDATE`
- Publish success: `topic=am-stock-price-update`
- OHLC ingestion on `market-data-ohlc-ingestion`

### Portfolio consumer (broken / idle)

`am-portfolio-dev` in the last ~60 minutes:

- **`[LivePrice]` batches: 0**
- Repeated: `Node -1 disconnected` for groups including `am-portfolio-live-price-group`
- Heavy Kafka client bootstrap / SCRAM config churn in logs
- Kafka MCP `broker_health` against `kafka.asrax.in:8890`: **`ok: false`**, `controller_present: false`

Conclusion: **market publishes live ticks; portfolio is not reliably consuming them**, so Redis/Mongo tick refresh for `previousClose` stalls while LTP can still be refreshed via the am-market OHLC/live API path used by `MarketDataService`.

### Mongo path used by portfolio quotes

Holdings/heatmap path queries `stock_prices_cache` (seen in logs):

```text
find ... StockPriceDocument in collection: stock_prices_cache
symbols: RELIANCE, TCS, INFY
```

During cash hours, `MarketDataService.finalizeMarketData` **does not** run hist repair for “wrong but distinct” previousClose (only after hours). Comment in code: keep Kafka/am-market previousClose during cash hours. When Kafka is down, that leaves **stale Mongo previousClose** in place while LTP updates → **wrong 1D%**.

---

## Code paths (portfolio)

Confirmed by code trace on this branch ([Trace LTP 1D% code paths](bcbc24be-171f-409b-a2ca-d9951ec33d8c)):

1. **Kafka write path** — `StockPriceUpdateConsumerService`  
   - Topic: `am-stock-price-update`  
   - Validates `previousCloseDate` via `PreviousCloseSession` (VERIFIED / UNVERIFIED / REJECTED)  
   - Writes `StockPriceDocument` → Mongo `stock_prices_cache` + Redis  

2. **Read path** — `SessionQuoteService` → `MarketDataService`  
   - Holdings/overview quotes use `QuoteFreshness.NORMAL` with `skipHistRepair=true` after cash close (fast path)  
   - Waterfall: L1 → Redis → Mongo → am-market OHLC  
   - Cash hours: skip `repairWrongDistinctPreviousClose`  
   - Result: live LTP + stale prev possible when Kafka/Mongo prev is old  

3. **Holdings day %** — `PortfolioCalculator.enrichHolding`  
   - Field clients map: `percentageChange` (per symbol), `todayGainLossPercentage` (qty-weighted)  
   - Uses `apiItem.getPreviousClose()` then Mongo fallback; **never OHLC open**  
   - Formula OK; input prev wrong  

4. **Freshness labels** (do not confuse with day baseline)  
   - Envelope `priceFreshness`: `LIVE` only if cash open and newest `priceAsOf` ≤ 90s; else `AS_OF`  
   - Per-holding `priceSource`: `LIVE` / `LAST` / `COST_BASIS` / `EOD_NAV`  

5. **Equity Insider** — market UI (not portfolio holdings path)  
   - Header day % from `/v1/market-data/live-ltp` (correct prev 1349.1)  
   - Live tape via STOMP `/topic/stock/{symbol}` from am-market  
   - Chart is multi-timeframe performance (default 1Y), not the same SoT as header 1D  

---

## Root cause (ranked)

1. **Primary:** Portfolio live-price Kafka consumer not ingesting (`LivePrice` idle + broker disconnects) → `stock_prices_cache.previousClose` stuck on an older session value (**1373.9**).  
2. **Amplifier:** During cash hours, portfolio market-data **refuses to hist-repair** a previousClose that is distinct from LTP but still wrong → stale baseline keeps driving 1D%.  
3. **Secondary UX:** Equity Insider chart default **1Y** makes −12.33% look like a “wrong 1D%” next to a correct header (−0.99%).  
4. **Minor LTP drift** (1338 vs 1335.7): tick timing / cache layer, not the main bug.

---

## Redis / DB / Kafka checklist

| Layer | Status | Notes |
|-------|--------|-------|
| Kafka produce (market-data) | OK | Publishing `am-stock-price-update` |
| Kafka consume (portfolio) | Failing / idle | Disconnects; 0 LivePrice batches in 60m |
| Kafka MCP health | Unhealthy | `ok: false`, no controller |
| Mongo `stock_prices_cache` | Serving reads | Queried for RELIANCE; carries stale previousClose |
| Redis quote cache | Likely stale/partial | Fed by same consumer; not refreshed while Kafka idle |
| Market live-ltp API | Correct | Authoritative day baseline for Insider |

Local Docker Kafka: pull of Redpanda was started for local consumer experiments; it does **not** replace am-dev SCRAM cluster. Fix must restore portfolio’s consume path to `kafka.asrax.in` (or dual-read live-ltp for previousClose during cash hours).

---

## Holdings vs Heatmap (same book, different tiles)

Both use the **same wrong previousClose** (~1373.9). LTP can still differ by a few rupees (holdings cache overlay vs heatmap live map), so 1D% strings differ slightly (−2.61% vs −2.78%) while both disagree with market (−0.99%). Fixing the shared baseline aligns both pages.

## Image 3 — `401` on `/v1/portfolios/list`

Not a price bug. Browser session / Bearer token was missing or expired (`Full authentication is required`). Re-login or refresh the Keycloak token; portfolio APIs require a valid JWT.

## Recommended fix (this hotfix)

1. **Code (shipped on branch):** Run `repairWrongDistinctPreviousClose` during cash hours; do not mark Mongo previousClose authoritative while cash is open (stale Kafka → stale Mongo).  
2. **Ops:** Restore portfolio Kafka consumer to `am-stock-price-update` so Redis/Mongo priors stay fresh.  
3. **UI:** Label Equity Insider chart period (1Y vs 1D).  
4. **Do not** change day-% arithmetic without fixing the baseline.

---

## Verification commands (already run)

```text
# Market (truth for day %)
GET https://am-dev.asrax.in/market/v1/market-data/live-ltp?symbols=RELIANCE
→ lastPrice=1335.7 previousClose=1349.1 changePercent=-0.99

# Portfolio (wrong baseline)
POST .../portfolio/.../advanced {includeHeatmap,includeMovers}
→ RELIANCE price=1335.7 previousClose=1373.9 changePercent=-2.78 priceSource=LIVE
```

Pass criteria after fix: portfolio heatmap/holdings/movers `previousClose` for RELIANCE equals market live-ltp `previousClose` (±0.05), and 1D% matches Insider header.
