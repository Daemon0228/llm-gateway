package dev.daemon.gateway.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public class TokenCache {
    private static final Logger LOG = LoggerFactory.getLogger(TokenCache.class);
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public TokenCache(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    public TokenPrincipal get(String hash) {
        try {
            String value = redis.opsForValue().get(key(hash));
            return value == null ? null : json.readValue(value, TokenPrincipal.class);
        } catch (DataAccessException | JsonProcessingException unavailable) {
            LOG.warn("Authentication cache unavailable; querying database");
            return null;
        }
    }

    public void put(String hash, TokenPrincipal principal) {
        try {
            redis.opsForValue().set(key(hash), json.writeValueAsString(principal), Duration.ofSeconds(60));
        } catch (DataAccessException | JsonProcessingException unavailable) {
            LOG.warn("Authentication cache could not be updated");
        }
    }

    public void evict(String hash) {
        try {
            redis.delete(key(hash));
        } catch (DataAccessException unavailable) {
            LOG.warn("Authentication cache invalidation failed");
        }
    }

    private String key(String hash) { return "auth:token:" + hash; }
}
