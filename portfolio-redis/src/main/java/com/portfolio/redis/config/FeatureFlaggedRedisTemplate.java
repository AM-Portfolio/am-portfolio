package com.portfolio.redis.config;

import com.am.libraries.featureflag.service.GrowthBookService;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SetOperations;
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
 * GrowthBook-gated {@link RedisTemplate} bypassing all
 * value/hash/zset/set/key/pipeline ops
 * whenever {@code redis-enabled} is false.
 */
public class FeatureFlaggedRedisTemplate<K, V> extends RedisTemplate<K, V> {

    private final GrowthBookService growthBookService;
    private final AtomicReference<Boolean> lastState = new AtomicReference<>();
    private volatile ValueOperations<K, V> valueOpsProxy;
    private volatile HashOperations<K, Object, Object> hashOpsProxy;
    private volatile ZSetOperations<K, V> zSetOpsProxy;
    private volatile SetOperations<K, V> setOpsProxy;

    public FeatureFlaggedRedisTemplate(GrowthBookService growthBookService) {
        this.growthBookService = growthBookService;
    }

    private boolean isRedisEnabled() {
        return RedisTemplateFlagSupport.isEnabled(growthBookService, lastState);
    }

    @Override
    public ValueOperations<K, V> opsForValue() {
        if (valueOpsProxy == null) {
            valueOpsProxy = RedisTemplateFlagSupport.wrapValueOps(super.opsForValue(), growthBookService, lastState);
        }
        return valueOpsProxy;
    }

    @Override
    public <HK, HV> HashOperations<K, HK, HV> opsForHash() {
        if (hashOpsProxy == null) {
            hashOpsProxy = RedisTemplateFlagSupport.wrapHashOps(super.opsForHash(), growthBookService, lastState);
        }
        @SuppressWarnings("unchecked")
        HashOperations<K, HK, HV> typed = (HashOperations<K, HK, HV>) (HashOperations<?, ?, ?>) hashOpsProxy;
        return typed;
    }

    @Override
    public ZSetOperations<K, V> opsForZSet() {
        if (zSetOpsProxy == null) {
            zSetOpsProxy = RedisTemplateFlagSupport.wrapZSetOps(super.opsForZSet(), growthBookService, lastState);
        }
        return zSetOpsProxy;
    }

    @Override
    public SetOperations<K, V> opsForSet() {
        if (setOpsProxy == null) {
            setOpsProxy = RedisTemplateFlagSupport.wrapSetOps(super.opsForSet(), growthBookService, lastState);
        }
        return setOpsProxy;
    }

    @Override
    public Set<K> keys(K pattern) {
        return isRedisEnabled() ? super.keys(pattern) : Collections.emptySet();
    }

    @Override
    public Boolean hasKey(K key) {
        return isRedisEnabled() ? super.hasKey(key) : Boolean.FALSE;
    }

    @Override
    public Boolean delete(K key) {
        return isRedisEnabled() ? super.delete(key) : RedisTemplateFlagSupport.releaseLocalLock(key);
    }

    @Override
    public Long delete(Collection<K> keys) {
        return isRedisEnabled() ? super.delete(keys) : RedisTemplateFlagSupport.releaseLocalLocks(keys);
    }

    @Override
    public Boolean expire(K key, long timeout, TimeUnit unit) {
        return isRedisEnabled() ? super.expire(key, timeout, unit) : Boolean.FALSE;
    }

    @Override
    public <T> T execute(RedisScript<T> script, List<K> keys, Object... args) {
        return isRedisEnabled() ? super.execute(script, keys, args) : null;
    }

    @Override
    public List<Object> executePipelined(RedisCallback<?> action) {
        return isRedisEnabled() ? super.executePipelined(action) : Collections.emptyList();
    }

    @Override
    public List<Object> executePipelined(RedisCallback<?> action, RedisSerializer<?> resultSerializer) {
        return isRedisEnabled() ? super.executePipelined(action, resultSerializer) : Collections.emptyList();
    }
}
