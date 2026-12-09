package com.portfolio.redis.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class PortfolioImportProgressRedisServiceTest {

    @Mock private StringRedisTemplate redis;
    @Mock private HashOperations<String, Object, Object> hashOperations;

    @Test
    void statusIsVisibleOnlyToItsOwner() {
        PortfolioImportProgressRedisService service = new PortfolioImportProgressRedisService(redis);
        ReflectionTestUtils.setField(service, "redisEnabled", true);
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
}
