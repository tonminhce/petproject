package com.shop.inventoryservice.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.cache.transaction.TransactionAwareCacheManagerProxy;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class InventoryCacheEvictionAfterCommitTest {

    private static final String CACHE = "inventory";

    private final ConcurrentMapCacheManager target = new ConcurrentMapCacheManager(CACHE);
    private final CacheManager cacheManager = new TransactionAwareCacheManagerProxy(target);
    private final InventoryCacheService service = new InventoryCacheService(cacheManager);

    @AfterEach
    void clearSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void warmEntryIsGoneImmediatelyAfterCommitSoNextReadSeesWrite() {
        UUID productId = UUID.randomUUID();
        target.getCache(CACHE).put(productId, "reserved=0");

        TransactionSynchronizationManager.initSynchronization();
        service.evictAfterCommit(productId);
        TransactionSynchronizationUtils.triggerAfterCommit();

        assertThat(target.getCache(CACHE).get(productId)).isNull();
    }

    @Test
    void evictAfterCommitWithoutTransactionEvictsImmediately() {
        UUID productId = UUID.randomUUID();
        target.getCache(CACHE).put(productId, "reserved=0");

        service.evictAfterCommit(productId);

        assertThat(target.getCache(CACHE).get(productId)).isNull();
    }
}
