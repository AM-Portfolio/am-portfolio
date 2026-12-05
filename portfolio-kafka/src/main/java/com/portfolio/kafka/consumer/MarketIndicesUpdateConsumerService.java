package com.portfolio.kafka.consumer;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Service;

import com.portfolio.redis.service.MarketIndexIndicesRedisService;
import com.am.common.investment.model.events.MarketIndexIndicesPriceUpdateEvent;
import com.fasterxml.jackson.databind.ObjectMapper;

@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.kafka.enabled", havingValue = "true", matchIfMissing = false)
public class MarketIndicesUpdateConsumerService {

    private final ObjectMapper objectMapper;
    @org.springframework.lang.Nullable
    private final MarketIndexIndicesRedisService marketIndexIndicesRedisService;

    @KafkaListener(topics = "${app.kafka.market-index.topic:${app.kafka.market-index.consumer.topic:nse-stock-indices-update}}", groupId = "${app.kafka.market-index.consumer.id:am-market-index-group-1}", containerFactory = "kafkaListenerContainerFactory")
    public void consume(String message, Acknowledgment acknowledgment) {
        try {
            MarketIndexIndicesPriceUpdateEvent event = objectMapper.readValue(message,
                    MarketIndexIndicesPriceUpdateEvent.class);
            processMessage(event);
            acknowledgment.acknowledge();
        } catch (Exception e) {
            log.error("Failed to process market index message. Error: {}", e.getMessage());
        }
    }

    private void processMessage(MarketIndexIndicesPriceUpdateEvent event) {
        if (marketIndexIndicesRedisService != null && event != null && event.getMarketIndices() != null) {
            marketIndexIndicesRedisService.cacheMarketIndexIndicesUpdateBatch(event.getMarketIndices());
        }
    }
}
