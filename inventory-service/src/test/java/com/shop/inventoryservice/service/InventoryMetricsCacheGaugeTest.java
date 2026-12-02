package com.shop.inventoryservice.service;

import com.shop.inventoryservice.config.CacheConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.cache.CacheManager;
import org.springframework.cache.transaction.TransactionAwareCacheDecorator;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import static org.assertj.core.api.Assertions.assertThat;

class InventoryMetricsCacheGaugeTest {

    @Test
    void productionCacheConfigRegistersInventoryCacheGauges() {
        LettuceConnectionFactory connectionFactory = new LettuceConnectionFactory("localhost", 6379);
        RedisCacheManager.RedisCacheManagerBuilder builder = RedisCacheManager.builder(connectionFactory);
        new CacheConfig().redisCacheManagerCustomizer(connectionFactory).customize(builder);
        CacheManager cacheManager = builder.build();
        assertThat(cacheManager.getCache("inventory")).isInstanceOf(TransactionAwareCacheDecorator.class);

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new InventoryMetrics(registry, cacheManager);

        assertThat(registry.find("inventory.cache.hit").tag("cache", "inventory").gauge()).isNotNull();
        assertThat(registry.find("inventory.cache.miss").tag("cache", "inventory").gauge()).isNotNull();
    }
}
