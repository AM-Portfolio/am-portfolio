package com.portfolio.redis.service;

import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.serializer.RedisSerializer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Shared Redis batching and non-blocking {@code SCAN} utilities for {@code portfolio-redis}.
 */
final class RedisPipelineSupport {

    static final int CHUNK_SIZE = 500;

    private RedisPipelineSupport() {}

    @SuppressWarnings("unchecked")
    static <V> void pipelineSetEx(RedisTemplate<String, V> template, Map<String, V> entries, long ttlSeconds) {
        if (template == null || entries == null || entries.isEmpty()) {
            return;
        }
        RedisSerializer<String> keySer = (RedisSerializer<String>) template.getKeySerializer();
        RedisSerializer<V> valSer = (RedisSerializer<V>) template.getValueSerializer();
        List<Map.Entry<String, V>> list = new ArrayList<>(entries.entrySet());
        for (int i = 0; i < list.size(); i += CHUNK_SIZE) {
            int end = Math.min(i + CHUNK_SIZE, list.size());
            List<Map.Entry<String, V>> chunk = list.subList(i, end);
            template.executePipelined((RedisCallback<?>) connection -> {
                for (Map.Entry<String, V> e : chunk) {
                    if (e.getKey() == null || e.getValue() == null) {
                        continue;
                    }
                    byte[] k = keySer.serialize(e.getKey());
                    byte[] v = valSer.serialize(e.getValue());
                    if (k != null && v != null) {
                        if (ttlSeconds > 0) {
                            connection.setEx(k, ttlSeconds, v);
                        } else {
                            connection.set(k, v);
                        }
                    }
                }
                return null;
            });
        }
    }

    static <V> List<String> scanKeys(RedisTemplate<String, V> template, String pattern, int maxCount) {
        if (template == null || pattern == null || pattern.isBlank()) {
            return List.of();
        }
        List<String> keys = new ArrayList<>();
        ScanOptions options = ScanOptions.scanOptions().match(pattern).count(200).build();
        try (var cursor = template.scan(options)) {
            while (cursor.hasNext()) {
                Object raw = cursor.next();
                if (raw != null) {
                    keys.add(raw.toString());
                    if (maxCount > 0 && keys.size() >= maxCount) {
                        break;
                    }
                }
            }
        }
        return keys;
    }
}
