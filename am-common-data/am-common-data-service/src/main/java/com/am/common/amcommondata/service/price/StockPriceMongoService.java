package com.am.common.amcommondata.service.price;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import com.am.common.amcommondata.document.price.StockPriceDocument;
import com.am.common.amcommondata.repository.price.StockPriceMongoRepository;
import com.mongodb.MongoSocketException;
import com.mongodb.MongoTimeoutException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class StockPriceMongoService {

    private static final int MAX_BULK_CHUNK_SIZE = 100;
    private static final int MAX_UPSERT_ATTEMPTS = 3;
    private static final long[] RETRY_BACKOFF_MS = {200L, 500L};

    private final StockPriceMongoRepository stockPriceMongoRepository;
    private final MongoTemplate mongoTemplate;

    public void saveAll(List<StockPriceDocument> prices) {
        if (prices == null || prices.isEmpty()) {
            return;
        }
        List<StockPriceDocument> valid = new ArrayList<>(prices.size());
        for (StockPriceDocument price : prices) {
            if (price != null && price.getSymbol() != null) {
                valid.add(price);
            }
        }
        if (valid.isEmpty()) {
            return;
        }
        log.debug("Saving {} stock prices to MongoDB using bulk upsert", valid.size());
        for (int start = 0; start < valid.size(); start += MAX_BULK_CHUNK_SIZE) {
            int end = Math.min(start + MAX_BULK_CHUNK_SIZE, valid.size());
            saveChunkWithRetry(valid.subList(start, end));
        }
    }

    private void saveChunkWithRetry(List<StockPriceDocument> chunk) {
        for (int attempt = 1; attempt <= MAX_UPSERT_ATTEMPTS; attempt++) {
            try {
                executeBulkUpsert(chunk);
                return;
            } catch (Exception e) {
                boolean transientError = isTransientMongoException(e);
                if (!transientError || attempt == MAX_UPSERT_ATTEMPTS) {
                    log.error("Failed to save stock prices chunk (size={}, attempt={}/{}) to MongoDB",
                            chunk.size(), attempt, MAX_UPSERT_ATTEMPTS, e);
                    throw new IllegalStateException("Stock price bulk upsert failed", e);
                }
                long backoffMs = RETRY_BACKOFF_MS[Math.min(attempt - 1, RETRY_BACKOFF_MS.length - 1)];
                log.warn("Transient MongoDB error saving stock prices (size={}, attempt={}/{}), retrying in {}ms: {}",
                        chunk.size(), attempt, MAX_UPSERT_ATTEMPTS, backoffMs, e.getMessage());
                sleepQuietly(backoffMs);
            }
        }
    }

    private void executeBulkUpsert(List<StockPriceDocument> chunk) {
        List<String> symbols = new ArrayList<>(chunk.size());
        for (StockPriceDocument price : chunk) {
            symbols.add(price.getSymbol());
        }
        Map<String, Long> existingTimestamps = loadExistingTimestamps(symbols);
        BulkOperations bulkOps = mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, StockPriceDocument.class);
        int ops = 0;
        for (StockPriceDocument price : chunk) {
            Long existingTs = existingTimestamps.get(price.getSymbol());
            if (existingTs != null && price.getTimestamp() != null && price.getTimestamp() < existingTs) {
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

            if (price.getPreviousClose() != null) {
                update.set("previousClose", price.getPreviousClose());
                update.set("previousCloseDate", price.getPreviousCloseDate());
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
            ops++;
        }
        if (ops > 0) {
            bulkOps.execute();
        }
    }

    private Map<String, Long> loadExistingTimestamps(List<String> symbols) {
        Map<String, Long> map = new HashMap<>();
        if (symbols == null || symbols.isEmpty()) {
            return map;
        }
        Query q = new Query(Criteria.where("_id").in(symbols));
        q.fields().include("_id").include("timestamp");
        List<StockPriceDocument> docs = mongoTemplate.find(q, StockPriceDocument.class);
        if (docs != null) {
            for (StockPriceDocument d : docs) {
                if (d != null && d.getSymbol() != null && d.getTimestamp() != null) {
                    map.put(d.getSymbol(), d.getTimestamp());
                }
            }
        }
        return map;
    }

    private static boolean isTransientMongoException(Throwable throwable) {
        Throwable cur = throwable;
        while (cur != null) {
            if (cur instanceof DataAccessResourceFailureException
                    || cur instanceof MongoSocketException
                    || cur instanceof MongoTimeoutException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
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
