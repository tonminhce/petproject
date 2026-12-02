package com.shop.inventoryservice.service;

import com.shop.inventoryservice.entity.Inventory;
import com.shop.inventoryservice.entity.Reservation;
import com.shop.inventoryservice.constant.ReservationStatus;
import com.shop.inventoryservice.repository.InventoryRepository;
import com.shop.inventoryservice.repository.ReservationRepository;
import com.shop.inventoryservice.service.InventoryCacheService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntSupplier;

@Component
@RequiredArgsConstructor
@Slf4j
public class ReservationCleanupScheduler {

    private static final List<String> RETENTION_STATUSES = List.of(
        ReservationStatus.EXPIRED.name(), ReservationStatus.RELEASED.name());

    private final ReservationRepository reservationRepository;
    private final InventoryRepository inventoryRepository;
    private final InventoryCacheService cacheService;
    private final InventoryEventPublisher publisher;
    private final PlatformTransactionManager txManager;

    @Value("${inventory.reservation-cleanup-batch-size:500}")
    private int batchSize;

    @Scheduled(fixedDelayString = "${inventory.reservation-cleanup-interval-ms:60000}",
               initialDelayString = "${inventory.reservation-cleanup-initial-delay-ms:60000}")
    public void releaseAllExpiredReservations() {
        TransactionTemplate txTemplate = new TransactionTemplate(txManager);
        try {
            int total = 0;
            while (true) {
                Integer processed = txTemplate.execute(status -> {
                    List<Reservation> batch = reservationRepository.findByStatusAndExpiresAtBefore(
                        ReservationStatus.PENDING, Instant.now(), PageRequest.of(0, batchSize));
                    if (batch.isEmpty()) {
                        return 0;
                    }
                    releaseBatch(batch);
                    return batch.size();
                });
                if (processed == null || processed == 0) {
                    break;
                }
                total += processed;
            }
            if (total > 0) {
                log.info("Expired-reservation sweep released {} reservation(s)", total);
            }
        } catch (Exception ex) {
            log.error("Expired-reservation sweep failed - will retry next cycle", ex);
        }
    }

    private void releaseBatch(List<Reservation> batch) {
        Map<UUID, Integer> claimedByProduct = new LinkedHashMap<>();
        for (Reservation reservation : batch) {
            int claimed = reservationRepository.claimForExpiry(
                reservation.getId(), ReservationStatus.PENDING, ReservationStatus.EXPIRED);
            if (claimed == 0) {
                continue;
            }
            claimedByProduct.merge(reservation.getProductId(), reservation.getQuantity(), Integer::sum);
        }
        claimedByProduct.forEach((productId, quantity) -> {
            int released = inventoryRepository.releaseReserved(productId, quantity);
            if (released == 0) {
                log.error("Expiry sweep could not release {} reserved unit(s) for product {} - "
                        + "the reserved counter is lower than the claimed holds. "
                        + "Stock accounting needs manual reconciliation.", quantity, productId);
            }
            cacheService.evictAfterCommit(productId);
        });

        for (Reservation reservation : batch) {
            inventoryRepository.findByProductId(reservation.getProductId()).ifPresent(inventory -> {
                publisher.publishReleased(inventory, reservation, "PENDING");
            });
        }
    }

    @Scheduled(cron = "${inventory.reservation-retention-cron:0 0 4 * * *}")
    public void purgeOldExpiredReservations() {
        Instant cutoff = Instant.now().minus(30, ChronoUnit.DAYS);
        try {
            int deleted = purgeInBatches(() ->
                reservationRepository.deleteRetentionBatch(RETENTION_STATUSES, cutoff, batchSize));
            if (deleted > 0) {
                log.info("Purged {} EXPIRED/RELEASED reservations older than 30 days", deleted);
            }
        } catch (Exception ex) {
            log.error("Reservation retention purge failed - needs ops attention", ex);
        }
    }

    private int purgeInBatches(IntSupplier batchDelete) {
        TransactionTemplate txTemplate = new TransactionTemplate(txManager);
        int total = 0;
        while (true) {
            Integer deleted = txTemplate.execute(status -> batchDelete.getAsInt());
            int count = deleted == null ? 0 : deleted;
            total += count;
            if (count < batchSize) {
                return total;
            }
        }
    }
}
