package com.portfolio.redis.service;

import java.util.Collections;
import org.springframework.beans.factory.annotation.Value;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.util.Set;

@Slf4j
@Service
public class UserSessionRedisService {

    @org.springframework.beans.factory.annotation.Value("${cache.redis.enabled:true}")
    private boolean isRedisEnabled;
    @Nullable
    private final StringRedisTemplate redisTemplate;

    @Value("${REDIS_KEY_PREFIX:portfolio:}")
    private String redisKeyPrefix;

    public UserSessionRedisService(@Nullable StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    private String activeUsersKey() {
        return redisKeyPrefix + "active_users";
    }

    public void addActiveUser(String userId) {
        if (!isRedisEnabled || redisTemplate == null || userId == null)
            return;
        try {
            redisTemplate.opsForSet().add(activeUsersKey(), userId);
        } catch (Throwable e) {
            log.warn("UserSession addActiveUser fail-open: {}", e.getMessage());
        }
    }

    public void removeActiveUser(String userId) {
        if (!isRedisEnabled || redisTemplate == null || userId == null)
            return;
        try {
            redisTemplate.opsForSet().remove(activeUsersKey(), userId);
        } catch (Throwable e) {
            log.warn("UserSession removeActiveUser fail-open: {}", e.getMessage());
        }
    }

    public boolean isUserActive(String userId) {
        if (!isRedisEnabled || redisTemplate == null || userId == null)
            return false;
        try {
            return Boolean.TRUE.equals(redisTemplate.opsForSet().isMember(activeUsersKey(), userId));
        } catch (Throwable e) {
            log.warn("UserSession isUserActive fail-open: {}", e.getMessage());
            return false;
        }
    }

    public Set<String> getActiveUsers() {
        if (!isRedisEnabled || redisTemplate == null)
            return Collections.emptySet();
        try {
            Set<String> members = redisTemplate.opsForSet().members(activeUsersKey());
            return members != null ? members : Collections.emptySet();
        } catch (Throwable e) {
            log.warn("UserSession getActiveUsers fail-open: {}", e.getMessage());
            return Collections.emptySet();
        }
    }
}
