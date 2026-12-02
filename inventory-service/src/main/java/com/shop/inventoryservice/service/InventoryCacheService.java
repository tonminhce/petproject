package com.shop.inventoryservice.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.transaction.TransactionAwareCacheDecorator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class InventoryCacheService {

    private static final String CACHE_NAME = "inventory";

    private final CacheManager cacheManager;

    public void evict(UUID productId) {
        evictQuietly(productId, false);
    }

    public void evictAfterCommit(UUID productId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evictQuietly(productId, true);
                }
            });
        } else {
            evictQuietly(productId, false);
        }
    }

    private void evictQuietly(UUID productId, boolean bypassTransactionDeferral) {
        try {
            Cache cache = cacheManager.getCache(CACHE_NAME);
            if (cache == null) {
                return;
            }
            Cache target = bypassTransactionDeferral && cache instanceof TransactionAwareCacheDecorator decorator
                ? decorator.getTargetCache()
                : cache;
            target.evict(productId);
        } catch (Exception ex) {
            log.warn("Failed to evict inventory cache for productId {}: {}", productId, ex.getMessage());
        }
    }
}
