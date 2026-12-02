package com.am.common.amcommondata.service.price;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    private final StockPriceMongoRepository stockPriceMongoRepository;
    private final MongoTemplate mongoTemplate;

    public void saveAll(List<StockPriceDocument> prices) {
        if (prices == null || prices.isEmpty()) {
            return;
        }
        log.debug("Saving {} stock prices to MongoDB using bulk upsert", prices.size());
        try {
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
            }
            bulkOps.execute();
        } catch (Exception e) {
            log.error("Failed to save stock prices to MongoDB", e);
            throw new IllegalStateException("Stock price bulk upsert failed", e);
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
