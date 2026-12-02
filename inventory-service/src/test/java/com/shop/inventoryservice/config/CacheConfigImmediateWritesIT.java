package com.shop.inventoryservice.config;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.testcontainers.containers.GenericContainer;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class CacheConfigImmediateWritesIT {

    @SuppressWarnings("resource")
    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;

    @BeforeAll
    static void startRedis() {
        REDIS.start();
        connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory.afterPropertiesSet();
    }

    @AfterAll
    static void stopRedis() {
        connectionFactory.destroy();
        REDIS.stop();
    }

    @Test
    void productionCacheConfigWritesAreVisibleToRedisImmediately() {
        RedisCacheManager.RedisCacheManagerBuilder builder = RedisCacheManager.builder(connectionFactory);
        new CacheConfig().redisCacheManagerCustomizer(connectionFactory).customize(builder);
        CacheManager cacheManager = builder.build();
        Cache cache = cacheManager.getCache("inventory");

        for (int i = 0; i < 50; i++) {
            String key = "product-" + i;
            cache.put(key, "reserved=" + i);
            try (RedisConnection connection = connectionFactory.getConnection()) {
                byte[] stored = connection.stringCommands().get(("inventory::" + key).getBytes(StandardCharsets.UTF_8));
                assertThat(stored).as("write %s visible right after put", key).isNotNull();
            }
        }
    }
}
