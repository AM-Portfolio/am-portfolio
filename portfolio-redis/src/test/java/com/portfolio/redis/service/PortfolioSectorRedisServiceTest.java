package com.portfolio.redis.service;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PortfolioSectorRedisServiceTest {

    @SuppressWarnings("unchecked")
    @Test
    void putAll_updatesL1SynchronouslyAndOffloadsRedisPipelineWrite() throws Exception {
        RedisTemplate<String, Object> tpl = mock(RedisTemplate.class);
        when(tpl.getKeySerializer()).thenReturn((org.springframework.data.redis.serializer.RedisSerializer) new StringRedisSerializer());
        when(tpl.getValueSerializer()).thenReturn((org.springframework.data.redis.serializer.RedisSerializer) new StringRedisSerializer());

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        when(tpl.executePipelined(any(RedisCallback.class))).thenAnswer(inv -> {
            started.countDown();
            release.await(2, TimeUnit.SECONDS);
            writes.incrementAndGet();
            return List.of();
        });

        PortfolioSectorRedisService svc = new PortfolioSectorRedisService(tpl);
        ReflectionTestUtils.setField(svc, "redisEnabled", true);
        ReflectionTestUtils.setField(svc, "keyPrefix", "portfolio:sector:");
        ReflectionTestUtils.setField(svc, "ttlHours", 72L);

        long startMs = System.currentTimeMillis();
        svc.putAll(Map.of(
                "TCS",
                new PortfolioSectorRedisService.SectorMeta("TCS", "IT", "Software", "Large Cap", 100.0, "TCS Ltd")));
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertTrue(elapsedMs < 200L, "putAll should not block caller thread on slow Redis pipeline");
        Map<String, PortfolioSectorRedisService.SectorMeta> cached = svc.getBySymbols(List.of("TCS"));
        assertNotNull(cached.get("TCS"));
        assertEquals("IT", cached.get("TCS").sector());

        assertTrue(started.await(1, TimeUnit.SECONDS), "Async Redis write should start on background executor");
        release.countDown();
        for (int i = 0; i < 20 && writes.get() == 0; i++) {
            Thread.sleep(25);
        }
        assertEquals(1, writes.get());
    }
}
