package com.portfolio.redis.service;

import java.util.Collections;
import org.springframework.beans.factory.annotation.Value;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserSessionRedisService {

    
    @org.springframework.beans.factory.annotation.Value("${cache.redis.enabled:true}")
    private boolean isRedisEnabled;
private final StringRedisTemplate redisTemplate;
    @Value("${REDIS_KEY_PREFIX:portfolio:}")
    private String redisKeyPrefix;

    private String activeUsersKey() {
        return redisKeyPrefix + "active_users";
    }

    public void addActiveUser(String userId) {
        if (!isRedisEnabled) return;
        redisTemplate.opsForSet().add(activeUsersKey(), userId);
    }

    public void removeActiveUser(String userId) {
        if (!isRedisEnabled) return;
        redisTemplate.opsForSet().remove(activeUsersKey(), userId);
    }

    public boolean isUserActive(String userId) {
        return Boolean.TRUE.equals(redisTemplate.opsForSet().isMember(activeUsersKey(), userId));
    }

    public Set<String> getActiveUsers() {
        return redisTemplate.opsForSet().members(activeUsersKey());
    }
}

