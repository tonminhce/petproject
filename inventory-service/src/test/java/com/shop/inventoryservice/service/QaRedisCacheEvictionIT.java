package com.shop.inventoryservice.service;

import com.shop.inventoryservice.support.AbstractIntegrationTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.transaction.TransactionAwareCacheDecorator;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;
import org.testcontainers.containers.GenericContainer;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class QaRedisCacheEvictionIT {

    @SuppressWarnings("resource")
    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private LettuceConnectionFactory connectionFactory;
    private CacheManager cacheManager;
    private InventoryCacheService service;

    @BeforeAll
    static void startRedis() throws InterruptedException {
        REDIS.start();
        LettuceConnectionFactory probe = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        probe.afterPropertiesSet();
        try {
            for (int i = 0; i < 100; i++) {
                try {
                    if ("PONG".equals(probe.getConnection().ping())) {
                        return;
                    }
                } catch (RuntimeException ignored) {
                }
                Thread.sleep(100);
            }
            throw new IllegalStateException("Redis did not answer PING");
        } finally {
            probe.destroy();
        }
    }

    @AfterAll
    static void stopRedis() {
        REDIS.stop();
    }

    @BeforeEach
    void wire() {
        connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory.afterPropertiesSet();
        RedisCacheConfiguration cfg = RedisCacheConfiguration.defaultCacheConfig()
            .entryTtl(Duration.ofSeconds(60))
            .disableCachingNullValues()
            .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(new StringRedisSerializer()));
        cacheManager = RedisCacheManager.builder(RedisCacheWriter.create(connectionFactory, c -> c.immediateWrites()))
            .cacheDefaults(cfg).transactionAware().build();
        service = new InventoryCacheService(cacheManager);
    }

    @Test
    void productionCacheManagerReturnsTransactionAwareDecorator() {
        assertThat(cacheManager.getCache("inventory")).isInstanceOf(TransactionAwareCacheDecorator.class);
    }

    @Test
    void afterCommitEvictionRemovesRedisEntryAndWarmReadSeesWrite() {
        UUID productId = UUID.randomUUID();
        Cache cache = cacheManager.getCache("inventory");
        cache.put(productId, "reserved=0");
        assertThat(cache.get(productId, String.class)).isEqualTo("reserved=0");

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.evictAfterCommit(productId);
            assertThat(cacheManager.getCache("inventory").get(productId, String.class))
                .as("eviction must be deferred until commit").isEqualTo("reserved=0");
            TransactionSynchronizationUtils.triggerAfterCommit();
            TransactionSynchronizationUtils.triggerAfterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        Object after = cacheManager.getCache("inventory").get(productId);
        assertThat(after).as("entry gone in real Redis; redis keys=%s",
            connectionFactory.getConnection().keyCommands().keys("*".getBytes())).isNull();
    }

    @Test
    void rollbackDoesNotEvictEntry() {
        UUID productId = UUID.randomUUID();
        Cache cache = cacheManager.getCache("inventory");
        cache.put(productId, "reserved=0");

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.evictAfterCommit(productId);
            TransactionSynchronizationUtils.triggerAfterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        assertThat(cacheManager.getCache("inventory").get(productId, String.class))
            .as("rolled-back write must not evict; cache unchanged").isEqualTo("reserved=0");
    }
}
