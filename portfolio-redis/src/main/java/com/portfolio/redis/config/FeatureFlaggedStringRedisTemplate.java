package com.portfolio.redis.config;

import com.am.libraries.featureflag.service.GrowthBookService;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.serializer.RedisSerializer;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * GrowthBook-gated {@link StringRedisTemplate} so {@code redis-enabled=false} bypasses all
 * StringRedisTemplate operations cleanly (ZSet warm active-users, locks, history jobs, pub sets).
 */
public class FeatureFlaggedStringRedisTemplate extends StringRedisTemplate {

    private final GrowthBookService growthBookService;
    private final AtomicReference<Boolean> lastState = new AtomicReference<>();
    private volatile ValueOperations<String, String> valueOpsProxy;
    private volatile HashOperations<String, Object, Object> hashOpsProxy;
    private volatile ZSetOperations<String, String> zSetOpsProxy;
    private volatile SetOperations<String, String> setOpsProxy;

    public FeatureFlaggedStringRedisTemplate(GrowthBookService growthBookService) {
        this.growthBookService = growthBookService;
    }

    private boolean enabled() {
        return RedisTemplateFlagSupport.isEnabled(growthBookService, lastState);
    }

    @Override
    public ValueOperations<String, String> opsForValue() {
        if (valueOpsProxy == null) {
            valueOpsProxy = RedisTemplateFlagSupport.wrapValueOps(super.opsForValue(), growthBookService, lastState);
        }
        return valueOpsProxy;
    }

    @Override
    public <HK, HV> HashOperations<String, HK, HV> opsForHash() {
        if (hashOpsProxy == null) {
            hashOpsProxy = RedisTemplateFlagSupport.wrapHashOps(super.opsForHash(), growthBookService, lastState);
        }
        @SuppressWarnings("unchecked")
        HashOperations<String, HK, HV> typed = (HashOperations<String, HK, HV>) (HashOperations<?, ?, ?>) hashOpsProxy;
        return typed;
    }

    @Override
    public ZSetOperations<String, String> opsForZSet() {
        if (zSetOpsProxy == null) {
            zSetOpsProxy = RedisTemplateFlagSupport.wrapZSetOps(super.opsForZSet(), growthBookService, lastState);
        }
        return zSetOpsProxy;
    }

    @Override
    public SetOperations<String, String> opsForSet() {
        if (setOpsProxy == null) {
            setOpsProxy = RedisTemplateFlagSupport.wrapSetOps(super.opsForSet(), growthBookService, lastState);
        }
        return setOpsProxy;
    }

    @Override
    public Set<String> keys(String pattern) {
        return enabled() ? super.keys(pattern) : Collections.emptySet();
    }

    @Override
    public Boolean hasKey(String key) {
        return enabled() ? super.hasKey(key) : Boolean.FALSE;
    }

    @Override
    public Boolean delete(String key) {
        return enabled() ? super.delete(key) : RedisTemplateFlagSupport.releaseLocalLock(key);
    }

    @Override
    public Long delete(Collection<String> keys) {
        return enabled() ? super.delete(keys) : RedisTemplateFlagSupport.releaseLocalLocks(keys);
    }

    @Override
    public Boolean expire(String key, long timeout, TimeUnit unit) {
        return enabled() ? super.expire(key, timeout, unit) : Boolean.FALSE;
    }

    @Override
    public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
        if (enabled()) {
            return super.execute(script, keys, args);
        }
        if (script != null && keys != null && keys.size() == 1 && args != null && args.length == 1
                && script.getScriptAsString().contains("del")) {
            long removed = RedisTemplateFlagSupport.releaseLocalLockIfOwner(keys.get(0), args[0]) ? 1L : 0L;
            if (script.getResultType() == Long.class) {
                return script.getResultType().cast(removed);
            }
        }
        return null;
    }

    @Override
    public List<Object> executePipelined(RedisCallback<?> action) {
        return enabled() ? super.executePipelined(action) : Collections.emptyList();
    }

    @Override
    public List<Object> executePipelined(RedisCallback<?> action, RedisSerializer<?> resultSerializer) {
        return enabled() ? super.executePipelined(action, resultSerializer) : Collections.emptyList();
    }
}
