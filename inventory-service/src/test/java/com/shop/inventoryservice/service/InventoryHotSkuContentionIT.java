package com.shop.inventoryservice.service;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.inventoryservice.dto.request.InventoryUpsertRequest;
import com.shop.inventoryservice.dto.request.ReserveRequest;
import com.shop.inventoryservice.repository.InventoryRepository;
import com.shop.inventoryservice.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class InventoryHotSkuContentionIT extends AbstractIntegrationTest {

    private static final int PAIRS = 60;
    private static final int STOCK = 1000;

    @Autowired InventoryService inventoryService;
    @Autowired ReservationService reservationService;
    @Autowired InventoryRepository inventoryRepository;

    @Test
    void concurrentReservesAndCommitsOnHotSkuNeverSurfaceVersionConflict() throws Exception {
        UUID productId = UUID.randomUUID();
        inventoryService.create(new InventoryUpsertRequest(productId, STOCK));
        List<UUID> pending = new ArrayList<>();
        for (int i = 0; i < PAIRS; i++) {
            pending.add(reservationService.reserveWithRetry(productId,
                new ReserveRequest(1, UUID.randomUUID())).reservationId());
        }

        AtomicInteger conflicts = new AtomicInteger();
        AtomicInteger otherFailures = new AtomicInteger();
        List<Callable<Void>> tasks = new ArrayList<>();
        for (UUID id : pending) {
            tasks.add(() -> {
                guarded(conflicts, otherFailures, () -> reservationService.commitWithRetry(id));
                return null;
            });
        }
        for (int i = 0; i < PAIRS; i++) {
            tasks.add(() -> {
                guarded(conflicts, otherFailures,
                    () -> reservationService.reserveWithRetry(productId, new ReserveRequest(1, UUID.randomUUID())));
                return null;
            });
        }

        ExecutorService exec = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Void>> futures = new ArrayList<>();
        try {
            for (Callable<Void> task : tasks) {
                futures.add(exec.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            for (Future<Void> f : futures) {
                f.get(120, TimeUnit.SECONDS);
            }
        } finally {
            exec.shutdownNow();
        }

        assertThat(conflicts.get()).as("INVENTORY_VERSION_CONFLICT surfaced to callers").isZero();
        assertThat(otherFailures.get()).isZero();
        var inventory = inventoryRepository.findByProductId(productId).orElseThrow();
        assertThat(inventory.getAvailableQuantity()).isEqualTo(STOCK - PAIRS);
        assertThat(inventory.getReservedQuantity()).isEqualTo(PAIRS);
    }

    private static void guarded(AtomicInteger conflicts, AtomicInteger otherFailures, Runnable action) {
        try {
            action.run();
        } catch (BusinessException ex) {
            if (ErrorCode.INVENTORY_VERSION_CONFLICT.getCode().equals(ex.getErrorCode())) {
                conflicts.incrementAndGet();
            } else {
                otherFailures.incrementAndGet();
            }
        } catch (RuntimeException ex) {
            otherFailures.incrementAndGet();
        }
    }
}
