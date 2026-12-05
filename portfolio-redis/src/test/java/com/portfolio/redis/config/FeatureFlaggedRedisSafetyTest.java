package com.portfolio.redis.config;

import com.am.libraries.featureflag.service.GrowthBookService;
import com.portfolio.redis.service.UserSessionRedisService;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisCommandTimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FeatureFlaggedRedisSafetyTest {

    @BeforeEach
    @AfterEach
    void resetCircuit() {
        RedisTemplateFlagSupport.CIRCUIT.reset();
    }

    @Test
    void featureFlaggedStringRedisTemplate_whenDisabled_returnsSafeNoOpsWithoutTouchingFactory() {
        GrowthBookService gb = mock(GrowthBookService.class);
        when(gb.isOn("redis-enabled")).thenReturn(false);

        RedisConnectionFactory factory = mock(RedisConnectionFactory.class);
        FeatureFlaggedStringRedisTemplate tpl = new FeatureFlaggedStringRedisTemplate(gb);
        tpl.setConnectionFactory(factory);
        tpl.afterPropertiesSet();

        assertNull(tpl.opsForValue().get("am-portfolio-dev:warm:active-users"));
        assertDoesNotThrow(() -> tpl.opsForValue().set("k", "v"));
        assertEquals(Set.of(), tpl.opsForZSet().rangeByScore("z", 0, Double.MAX_VALUE));
        assertEquals(Set.of(), tpl.opsForSet().members("s"));
        assertEquals(Set.of(), tpl.keys("am-portfolio-dev:*"));
        assertFalse(Boolean.TRUE.equals(tpl.hasKey("k")));
        assertFalse(Boolean.TRUE.equals(tpl.delete("k")));
        assertEquals(List.of(), tpl.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) connection -> null));
        verifyNoInteractions(factory);
    }

    @Test
    void userSessionRedisService_withNullTemplate_degradesSafely() {
        UserSessionRedisService svc = new UserSessionRedisService(null);
        ReflectionTestUtils.setField(svc, "isRedisEnabled", false);
        ReflectionTestUtils.setField(svc, "redisKeyPrefix", "am-portfolio-dev:");

        assertDoesNotThrow(() -> svc.addActiveUser("u1"));
        assertDoesNotThrow(() -> svc.removeActiveUser("u1"));
        assertEquals(Set.of(), svc.getActiveUsers());
        assertFalse(svc.isUserActive("u1"));
    }

    @Test
    void featureFlaggedStringRedisTemplate_whenDisabled_coordinatesLocalLockLifecycle() {
        GrowthBookService gb = mock(GrowthBookService.class);
        when(gb.isOn("redis-enabled")).thenReturn(false);

        RedisConnectionFactory factory = mock(RedisConnectionFactory.class);
        FeatureFlaggedStringRedisTemplate tpl = new FeatureFlaggedStringRedisTemplate(gb);
        tpl.setConnectionFactory(factory);
        tpl.afterPropertiesSet();

        String lockKey = "am-portfolio-dev:warm:lock:u1";
        assertTrue(Boolean.TRUE.equals(tpl.opsForValue().setIfAbsent(lockKey, "owner-1", java.time.Duration.ofMinutes(1))));
        assertFalse(Boolean.TRUE.equals(tpl.opsForValue().setIfAbsent(lockKey, "owner-2", java.time.Duration.ofMinutes(1))));

        assertTrue(Boolean.TRUE.equals(tpl.delete(lockKey)));
        assertTrue(Boolean.TRUE.equals(tpl.opsForValue().setIfAbsent(lockKey, "owner-2", java.time.Duration.ofMinutes(1))));

        var unlockScript = new org.springframework.data.redis.core.script.DefaultRedisScript<>(
                "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
                Long.class);
        assertEquals(0L, tpl.execute(unlockScript, List.of(lockKey), "wrong-owner"));
        assertFalse(Boolean.TRUE.equals(tpl.opsForValue().setIfAbsent(lockKey, "owner-3", java.time.Duration.ofMinutes(1))));
        assertEquals(1L, tpl.execute(unlockScript, List.of(lockKey), "owner-2"));
        assertTrue(Boolean.TRUE.equals(tpl.opsForValue().setIfAbsent(lockKey, "owner-3", java.time.Duration.ofMinutes(1))));
        assertTrue(Boolean.TRUE.equals(tpl.delete(lockKey)));
        verifyNoInteractions(factory);
    }

    @Test
    void redisAvailabilityGuard_tripsOnTransientFailureAndHalfOpenProbesAfterCooldown() throws Exception {
        RedisAvailabilityGuard guard = new RedisAvailabilityGuard(40L);
        assertTrue(guard.allowCall());
        assertFalse(guard.isOpen());

        guard.onFailure(new RedisCommandExecutionException("ERR wrong type"));
        assertTrue(guard.allowCall());
        assertFalse(guard.isOpen());

        guard.onFailure(new RedisCommandTimeoutException("Command timed out"));
        assertTrue(guard.isOpen());
        assertFalse(guard.allowCall());

        Thread.sleep(60L);
        assertTrue(guard.allowCall(), "Single half-open probe should be allowed after cooldown");
        assertFalse(guard.allowCall(), "Concurrent callers should fail-open while probe is active");

        guard.onSuccess();
        assertFalse(guard.isOpen());
        assertTrue(guard.allowCall());
    }

    @Test
    void featureFlaggedRedisTemplate_tripsCircuitOnConnectionFailureAndShortCircuitsSubsequentCalls() {
        GrowthBookService gb = mock(GrowthBookService.class);
        when(gb.isOn("redis-enabled")).thenReturn(true);

        RedisConnectionFactory factory = mock(RedisConnectionFactory.class);
        when(factory.getConnection()).thenThrow(new RedisConnectionFailureException("Unable to connect to Redis"));

        FeatureFlaggedRedisTemplate<String, Object> tpl = new FeatureFlaggedRedisTemplate<>(gb);
        tpl.setConnectionFactory(factory);
        tpl.afterPropertiesSet();

        assertNull(tpl.opsForValue().get("k1"));
        assertTrue(RedisTemplateFlagSupport.CIRCUIT.isOpen());

        assertNull(tpl.opsForValue().get("k2"));
        assertEquals(List.of(), tpl.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) c -> null));
        assertFalse(Boolean.TRUE.equals(tpl.hasKey("k3")));
        verify(factory, times(1)).getConnection();
    }
}
