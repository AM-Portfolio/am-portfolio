package com.am.common.amcommondata.service.price;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import com.am.common.amcommondata.document.price.StockPriceDocument;
import com.am.common.amcommondata.repository.price.StockPriceMongoRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class StockPriceMongoService {

    /** Relative drift threshold: keep stored previousClose when Kafka drifts by ≥15 bps. */
    static final double PREVIOUS_CLOSE_DRIFT_BPS = 0.0015;

    private final StockPriceMongoRepository stockPriceMongoRepository;
    private final MongoTemplate mongoTemplate;

    public void saveAll(List<StockPriceDocument> prices) {
        if (prices == null || prices.isEmpty()) {
            return;
        }
        log.debug("Saving {} stock prices to MongoDB using bulk upsert", prices.size());
        try {
            List<String> symbols = prices.stream()
                    .map(StockPriceDocument::getSymbol)
                    .filter(Objects::nonNull)
                    .distinct()
                    .collect(Collectors.toList());
            Map<String, StockPriceDocument> existing = symbols.isEmpty()
                    ? Map.of()
                    : getPrices(symbols);

            BulkOperations bulkOps = mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, StockPriceDocument.class);
            for (StockPriceDocument price : prices) {
                if (price == null || price.getSymbol() == null) {
                    continue;
                }
                Query query = new Query(Criteria.where("_id").is(price.getSymbol()));
                Update update = new Update()
                    .set("lastPrice", price.getLastPrice())
                    .set("openPrice", price.getOpenPrice())
                    .set("highPrice", price.getHighPrice())
                    .set("lowPrice", price.getLowPrice())
                    .set("timestamp", price.getTimestamp())
                    .set("updatedAt", price.getUpdatedAt());

                Double incomingPrev = price.getPreviousClose();
                StockPriceDocument prior = existing.get(price.getSymbol());
                Double storedPrev = prior != null ? prior.getPreviousClose() : null;
                Double prevToWrite = resolvePreviousCloseForWrite(storedPrev, incomingPrev, price.getLastPrice());
                if (prevToWrite != null) {
                    update.set("previousClose", prevToWrite);
                }

                if (price.getChange() != null) {
                    update.set("change", price.getChange());
                }
                if (price.getChangePercent() != null) {
                    update.set("changePercent", price.getChangePercent());
                }
                if (price.getExchange() != null && !price.getExchange().isBlank()) {
                    update.set("exchange", price.getExchange());
                }

                bulkOps.upsert(query, update);
            }
            bulkOps.execute();
        } catch (Exception e) {
            log.error("Failed to save stock prices to MongoDB", e);
        }
    }

    /**
     * Resolve which previousClose to write: incoming from Kafka or stored in Mongo.
     * Always accept first write, missing stored, or collapsed stored prior.
     * Trust incoming when lastPrice confirms market has moved from stored prev.
     */
    static Double resolvePreviousCloseForWrite(Double storedPrev, Double incomingPrev, Double lastPrice) {
        if (incomingPrev == null || incomingPrev <= 0 || !Double.isFinite(incomingPrev)) {
            return storedPrev != null && storedPrev > 0 ? storedPrev : null;
        }
        if (storedPrev == null || storedPrev <= 0 || !Double.isFinite(storedPrev)) {
            return incomingPrev;
        }
        if (lastPrice != null && lastPrice > 0) {
            double storedToCurrent = Math.abs(storedPrev - lastPrice) / lastPrice;
            if (storedToCurrent < 0.0005) {
                return incomingPrev;
            }
            double incomingToCurrent = Math.abs(incomingPrev - lastPrice) / lastPrice;
            if (incomingToCurrent < storedToCurrent * 0.5) {
                log.debug("Accepting incoming previousClose {} over stored {} (closer to LTP={})",
                        incomingPrev, storedPrev, lastPrice);
                return incomingPrev;
            }
        }
        double drift = Math.abs(incomingPrev - storedPrev) / storedPrev;
        if (drift < 0.05) {
            return incomingPrev;
        }
        log.debug("Large drift detected: keeping stored previousClose {} over Kafka {} (drift={})",
                storedPrev, incomingPrev, drift);
        return storedPrev;
    }

    public Map<String, StockPriceDocument> getPrices(List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) {
            return Map.of();
        }
        return stockPriceMongoRepository.findBySymbolIn(symbols)
                .stream()
                .collect(Collectors.toMap(StockPriceDocument::getSymbol, doc -> doc, (a, b) -> a, HashMap::new));
    }

    public List<StockPriceDocument> findAll() {
        return stockPriceMongoRepository.findAll();
    }
}
