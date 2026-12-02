package com.shop.promotionservice.service;

import com.shop.promotionservice.constant.UsageStatus;
import com.shop.promotionservice.entity.CouponUsageReservation;
import com.shop.promotionservice.repository.CampaignRepository;
import com.shop.promotionservice.repository.CampaignUserUsageRepository;
import com.shop.promotionservice.repository.CouponUsageReservationRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

@Component
@Slf4j
public class ReservationCleanupScheduler {

    private static final int MAX_LOCK_ATTEMPTS = 3;
    private static final long LOCK_RETRY_BACKOFF_MS = 50L;

    private final CouponUsageReservationRepository reservationRepository;
    private final CampaignRepository campaignRepository;
    private final CampaignUserUsageRepository campaignUserUsageRepository;
    private final PromotionEventPublisher eventPublisher;
    private final TransactionTemplate transactionTemplate;

    @Value("${shop.promotion.reservation-cleanup-batch-size:500}")
    private int batchSize;

    @Value("${shop.promotion.reservation-retention-days:30}")
    private int retentionDays;

    public ReservationCleanupScheduler(
            CouponUsageReservationRepository reservationRepository,
            CampaignRepository campaignRepository,
            CampaignUserUsageRepository campaignUserUsageRepository,
            PromotionEventPublisher eventPublisher,
            PlatformTransactionManager txManager) {
        this.reservationRepository = reservationRepository;
        this.campaignRepository = campaignRepository;
        this.campaignUserUsageRepository = campaignUserUsageRepository;
        this.eventPublisher = eventPublisher;
        this.transactionTemplate = new TransactionTemplate(txManager);
    }

    @Scheduled(fixedDelayString = "${shop.promotion.reservation-cleanup-interval-ms:60000}",
               initialDelayString = "${shop.promotion.reservation-cleanup-initial-delay-ms:60000}")
    public void releaseAllExpiredReservations() {
        try {
            int total = 0;
            java.util.concurrent.atomic.AtomicInteger expiredCounter =
                    new java.util.concurrent.atomic.AtomicInteger();
            while (true) {
                List<CouponUsageReservation> batch = reservationRepository.findByStatusAndExpiresAtBefore(
                    UsageStatus.PENDING, Instant.now(), PageRequest.of(0, batchSize));
                if (batch.isEmpty()) {
                    break;
                }
                int progressed = 0;
                for (CouponUsageReservation reservation : batch) {
                    try {
                        if (expireWithRetry(reservation)) {
                            expiredCounter.incrementAndGet();
                            progressed++;
                        }
                    } catch (RuntimeException ex) {
                        log.warn("Expiring reservation {} failed - skipped until next cycle", reservation.getId(), ex);
                    }
                }
                total += batch.size();
                if (progressed == 0) {
                    break;
                }
            }
            if (total > 0) {
                log.info("Expired-reservation sweep expired {} reservation(s)", expiredCounter.get());
            }
        } catch (Exception ex) {
            log.error("Expired-reservation sweep failed at batch boundary - will retry next cycle", ex);
        }
    }

    private boolean expireWithRetry(CouponUsageReservation reservation) {
        int attempt = 0;
        while (true) {
            try {
                Boolean expired = transactionTemplate.execute(status -> expire(reservation));
                return Boolean.TRUE.equals(expired);
            } catch (PessimisticLockingFailureException ex) {
                if (++attempt >= MAX_LOCK_ATTEMPTS || !pause(attempt)) {
                    throw ex;
                }
            }
        }
    }

    private boolean expire(CouponUsageReservation reservation) {
        Instant now = Instant.now();
        int claimed = reservationRepository.claimForExpiry(
            reservation.getId(), UsageStatus.PENDING, UsageStatus.EXPIRED, now);
        if (claimed == 0) {
            return false;
        }
        reservation.setReleasedAt(now);
        campaignRepository.releaseQuota(reservation.getCampaignId(), reservation.getDiscountAmount());
        campaignUserUsageRepository.releaseQuota(reservation.getCampaignId(), reservation.getUserId());
        campaignRepository.findById(reservation.getCampaignId()).ifPresent(campaign ->
                eventPublisher.publishReleased(campaign, reservation, UsageStatus.PENDING.name()));
        return true;
    }

    private boolean pause(int attempt) {
        try {
            Thread.sleep(LOCK_RETRY_BACKOFF_MS * attempt);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Scheduled(cron = "${shop.promotion.reservation-retention-cron:0 0 4 * * *}")
    public void purgeOldTerminalReservations() {
        try {
            int deleted = 0;
            while (true) {
                Integer processed = transactionTemplate.execute(status -> {
                    List<CouponUsageReservation> batch = reservationRepository.findTerminalBefore(
                        List.of(UsageStatus.RELEASED, UsageStatus.EXPIRED),
                        Instant.now().minus(retentionDays, ChronoUnit.DAYS),
                        PageRequest.of(0, batchSize));
                    if (batch.isEmpty()) {
                        return null;
                    }
                    reservationRepository.deleteAllInBatch(batch);
                    return batch.size();
                });
                if (processed == null || processed == 0) {
                    break;
                }
                deleted += processed;
            }
            if (deleted > 0) {
                log.info("Purged {} terminal reservation(s) older than {} day(s)",
                    deleted, retentionDays);
            }
        } catch (Exception ex) {
            log.error("Reservation retention purge failed - needs ops attention", ex);
        }
    }
}
