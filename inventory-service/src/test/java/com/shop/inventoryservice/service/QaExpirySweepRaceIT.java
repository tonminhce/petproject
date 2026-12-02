package com.shop.inventoryservice.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.shop.inventoryservice.constant.ReservationStatus;
import com.shop.inventoryservice.dto.request.InventoryUpsertRequest;
import com.shop.inventoryservice.dto.request.ReserveRequest;
import com.shop.inventoryservice.entity.Inventory;
import com.shop.inventoryservice.entity.Reservation;
import com.shop.inventoryservice.repository.InventoryRepository;
import com.shop.inventoryservice.repository.ReservationRepository;
import com.shop.inventoryservice.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class QaExpirySweepRaceIT extends AbstractIntegrationTest {

    private static final int ROUNDS = 5;
    private static final int EXPIRED = 20;
    private static final int COMMIT = 10;
    private static final int RELEASE = 10;
    private static final int STOCK = 100;

    @Autowired InventoryService inventoryService;
    @Autowired ReservationService reservationService;
    @Autowired ReservationCleanupScheduler cleanupScheduler;
    @Autowired InventoryRepository inventoryRepository;
    @Autowired ReservationRepository reservationRepository;

    @Test
    void expirySweepRacingCommitAndReleaseOnSameSkuNeverFailsAndKeepsCountsExact() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            runRound(round);
        }
    }

    private void runRound(int round) throws Exception {
        UUID productId = UUID.randomUUID();
        inventoryService.create(new InventoryUpsertRequest(productId, STOCK));
        List<UUID> expiredIds = new ArrayList<>();
        List<UUID> commitIds = new ArrayList<>();
        List<UUID> releaseIds = new ArrayList<>();
        for (int i = 0; i < EXPIRED; i++) expiredIds.add(reserve(productId));
        for (int i = 0; i < COMMIT; i++) commitIds.add(reserve(productId));
        for (int i = 0; i < RELEASE; i++) releaseIds.add(reserve(productId));
        for (UUID id : expiredIds) {
            Reservation r = reservationRepository.findById(id).orElseThrow();
            r.setExpiresAt(Instant.now().minusSeconds(60));
            reservationRepository.saveAndFlush(r);
        }

        Logger sweepLog = (Logger) LoggerFactory.getLogger(ReservationCleanupScheduler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        sweepLog.addAppender(appender);

        int parties = 2 + COMMIT + RELEASE;
        ExecutorService pool = Executors.newFixedThreadPool(parties);
        CyclicBarrier barrier = new CyclicBarrier(parties);
        ConcurrentLinkedQueue<Throwable> unexpected = new ConcurrentLinkedQueue<>();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int s = 0; s < 2; s++) {
                futures.add(pool.submit((Callable<Void>) () -> {
                    try {
                        barrier.await(30, TimeUnit.SECONDS);
                        cleanupScheduler.releaseAllExpiredReservations();
                    } catch (Throwable t) {
                        unexpected.add(t);
                    }
                    return null;
                }));
            }
            for (UUID id : commitIds) {
                futures.add(pool.submit((Callable<Void>) () -> {
                    try {
                        barrier.await(30, TimeUnit.SECONDS);
                        reservationService.commitWithRetry(id);
                    } catch (Throwable t) {
                        unexpected.add(t);
                    }
                    return null;
                }));
            }
            for (UUID id : releaseIds) {
                futures.add(pool.submit((Callable<Void>) () -> {
                    try {
                        barrier.await(30, TimeUnit.SECONDS);
                        reservationService.releaseWithRetry(id);
                    } catch (Throwable t) {
                        unexpected.add(t);
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get(120, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            sweepLog.detachAppender(appender);
        }

        List<String> sweepErrors = appender.list.stream()
            .filter(e -> e.getLevel().toInt() >= ch.qos.logback.classic.Level.ERROR_INT)
            .map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(unexpected).as("round %d: no deadlock or lock failure surfaced to callers", round).isEmpty();
        assertThat(sweepErrors).as("round %d: no sweep batch aborted", round).isEmpty();
        assertThat(statuses(expiredIds)).as("round %d: every expired hold swept", round)
            .containsOnly(ReservationStatus.EXPIRED);
        assertThat(statuses(commitIds)).as("round %d", round).containsOnly(ReservationStatus.COMMITTED);
        assertThat(statuses(releaseIds)).as("round %d", round).containsOnly(ReservationStatus.RELEASED);
        Inventory inv = inventoryRepository.findByProductId(productId).orElseThrow();
        assertThat(inv.getReservedQuantity()).as("round %d reserved", round).isZero();
        assertThat(inv.getAvailableQuantity()).as("round %d available", round).isEqualTo(STOCK - COMMIT);
    }

    private UUID reserve(UUID productId) {
        return reservationService.reserveWithRetry(productId, new ReserveRequest(1, UUID.randomUUID())).reservationId();
    }

    private List<ReservationStatus> statuses(List<UUID> ids) {
        return ids.stream().map(id -> reservationRepository.findById(id).orElseThrow().getStatus()).toList();
    }
}
