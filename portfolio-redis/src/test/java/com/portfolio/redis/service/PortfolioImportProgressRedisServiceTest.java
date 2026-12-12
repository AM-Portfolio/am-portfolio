package com.portfolio.redis.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

@ExtendWith(MockitoExtension.class)
class PortfolioImportProgressRedisServiceTest {

    @Mock private StringRedisTemplate redis;
    @Mock private HashOperations<String, Object, Object> hashOperations;

    @Test
    void savedEventWakesOnlyTheImportOwner() {
        var service = new PortfolioImportProgressRedisService(redis);
        when(redis.opsForHash()).thenReturn(hashOperations);
        when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),
                anyList(), any(Object[].class))).thenReturn(1L);

        var owner = service.waitForChange("job-1", "owner");
        var other = service.waitForChange("job-1", "other");
        assertFalse(owner.isDone());
        service.recordPortfolioSaved("job-1", "owner", "event-1", 1, 4, true);
        assertTrue(owner.isDone());
        assertFalse(other.isDone());
        other.complete(null);
    }

    @Test
    void statusIsVisibleOnlyToItsOwner() {
        PortfolioImportProgressRedisService service = new PortfolioImportProgressRedisService(redis);
        when(redis.opsForHash()).thenReturn(hashOperations);
        when(hashOperations.entries("portfolio:import:job:job-1")).thenReturn(Map.of(
                "importId", "job-1",
                "userId", "user-1",
                "status", "PROCESSING",
                "stage", "SAVING_PORTFOLIOS",
                "completedPortfolios", "2",
                "expectedPortfolios", "4",
                "holdingsCount", "18",
                "casDocumentReady", "false"));

        var ownStatus = service.get("job-1", "user-1");

        assertTrue(ownStatus.isPresent());
        assertEquals(2, ownStatus.get().getCompletedPortfolios());
        assertEquals(4, ownStatus.get().getExpectedPortfolios());
        assertFalse(service.get("job-1", "other-user").isPresent());
    }

    @Test
    void missingProgressWriteResultMustBeRetried() {
        var service = new PortfolioImportProgressRedisService(redis);
        assertThrows(PortfolioImportProgressRedisService.ProgressWriteException.class,
                () -> service.recordPortfolioSaved("job-1", "owner", "event-1", 1, 4, true));
    }

    @Test
    void subscribeNotifiesOwnerAndStopsAfterUnsubscribe() {
        var service = new PortfolioImportProgressRedisService(redis);
        var received = new java.util.ArrayList<com.portfolio.model.imports.PortfolioImportStatus>();
        when(redis.opsForHash()).thenReturn(hashOperations);
        when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),
                anyList(), any(Object[].class))).thenReturn(1L);
        when(hashOperations.entries("portfolio:import:job:job-2")).thenReturn(Map.of(
                "userId", "owner",
                "importId", "job-2",
                "status", "PROCESSING",
                "stage", "SAVING_PORTFOLIOS",
                "completedPortfolios", "1",
                "expectedPortfolios", "6",
                "holdingsCount", "10",
                "casDocumentReady", "false"));

        Runnable unsubscribe = service.subscribe("job-2", "owner", received::add);
        service.recordPortfolioSaved("job-2", "owner", "event-1", 6, 10, true);
        assertEquals(1, received.size());
        assertEquals(1, received.get(0).getCompletedPortfolios());

        unsubscribe.run();
        service.recordPortfolioSaved("job-2", "owner", "event-2", 6, 20, true);
        assertEquals(1, received.size());
    }
}
