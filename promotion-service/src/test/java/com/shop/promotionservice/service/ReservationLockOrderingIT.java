package com.shop.promotionservice.service;

import com.shop.common.core.exception.BusinessException;
import com.shop.promotionservice.constant.CampaignStatus;
import com.shop.promotionservice.constant.UsageStatus;
import com.shop.promotionservice.dto.request.ReserveRequest;
import com.shop.promotionservice.dto.response.ReservationResponse;
import com.shop.promotionservice.entity.Campaign;
import com.shop.promotionservice.repository.CampaignRepository;
import com.shop.promotionservice.repository.CouponUsageReservationRepository;
import com.shop.promotionservice.support.AbstractIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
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

class ReservationLockOrderingIT extends AbstractIntegrationTest {

    @Autowired
    private CampaignRepository campaignRepository;
    @Autowired
    private CouponUsageReservationRepository reservationRepository;
    @Autowired
    private ReservationRetryService reservationService;
    @Autowired
    private ReservationCleanupScheduler cleanupScheduler;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Campaign seedCampaign(String code) {
        Instant now = Instant.now();
        return campaignRepository.save(Campaign.builder()
            .code(code)
            .name("Lock ordering campaign " + code)
            .discountType(DiscountCalculator.TYPE_PERCENT)
            .discountValue(new BigDecimal("10.00"))
            .startsAt(now.minusSeconds(3600))
            .endsAt(now.plusSeconds(86400))
            .perUserLimit(1000)
            .status(CampaignStatus.ACTIVE)
            .build());
    }

    private ReserveRequest request(UUID userId, UUID orderId) {
        return new ReserveRequest(userId, orderId, new BigDecimal("199.99"));
    }

    private int usedCount(UUID campaignId) {
        return jdbcTemplate.queryForObject(
            "select used_count from campaign where id = ?", Integer.class, campaignId);
    }

    private int userUsedCount(UUID campaignId, UUID userId) {
        return jdbcTemplate.queryForObject(
            "select used_count from campaign_user_usage where campaign_id = ? and user_id = ?",
            Integer.class, campaignId, userId);
    }

    @Test
    @DisplayName("concurrent reserve and release for the same campaign and user never deadlock")
    void concurrentReserveAndReleaseOnSameCampaignAndUserDoNotDeadlock() throws Exception {
        Campaign campaign = seedCampaign("LOCK-ORDER-IT");
        UUID userId = UUID.randomUUID();
        int pairs = 20;

        List<UUID> reservationIds = new ArrayList<>();
        for (int i = 0; i < pairs; i++) {
            reservationIds.add(reservationService.reserveWithRetry("LOCK-ORDER-IT",
                request(userId, UUID.randomUUID())).reservationId());
        }

        ExecutorService pool = Executors.newFixedThreadPool(pairs * 2);
        CyclicBarrier barrier = new CyclicBarrier(pairs * 2);
        ConcurrentLinkedQueue<Throwable> unexpected = new ConcurrentLinkedQueue<>();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < pairs; i++) {
                UUID reservationId = reservationIds.get(i);
                futures.add(pool.submit((Callable<Void>) () -> {
                    try {
                        barrier.await(15, TimeUnit.SECONDS);
                        reservationService.reserveWithRetry("LOCK-ORDER-IT", request(userId, UUID.randomUUID()));
                    } catch (BusinessException ex) {
                        unexpected.add(ex);
                    } catch (Throwable ex) {
                        unexpected.add(ex);
                    }
                    return null;
                }));
                futures.add(pool.submit((Callable<Void>) () -> {
                    try {
                        barrier.await(15, TimeUnit.SECONDS);
                        reservationService.releaseWithRetry(reservationId);
                    } catch (Throwable ex) {
                        unexpected.add(ex);
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(120, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(unexpected).as("no deadlock or unexpected failure").isEmpty();
        assertThat(reservationRepository.findAll().stream()
            .filter(r -> r.getCampaignId().equals(campaign.getId()))
            .filter(r -> r.getStatus() == UsageStatus.RELEASED)).hasSize(pairs);
        assertThat(usedCount(campaign.getId())).isEqualTo(pairs);
        assertThat(userUsedCount(campaign.getId(), userId)).isEqualTo(pairs);
    }

    @Test
    @DisplayName("concurrent sweep and reserve for the same campaign and user never deadlock")
    void concurrentSweepAndReserveOnSameCampaignAndUserDoNotDeadlock() throws Exception {
        seedCampaign("LOCK-SWEEP-IT");
        UUID userId = UUID.randomUUID();
        Campaign campaign = campaignRepository.findByCode("LOCK-SWEEP-IT").orElseThrow();
        for (int i = 0; i < 20; i++) {
            reservationService.reserveWithRetry("LOCK-SWEEP-IT", request(userId, UUID.randomUUID()));
        }
        jdbcTemplate.update("update coupon_usage_reservation set expires_at = now() - interval '1 minute' "
            + "where campaign_id = ?", campaign.getId());

        ExecutorService pool = Executors.newFixedThreadPool(11);
        CyclicBarrier barrier = new CyclicBarrier(11);
        ConcurrentLinkedQueue<Throwable> unexpected = new ConcurrentLinkedQueue<>();
        List<Future<?>> futures = new ArrayList<>();
        try {
            futures.add(pool.submit((Callable<Void>) () -> {
                try {
                    barrier.await(15, TimeUnit.SECONDS);
                    cleanupScheduler.releaseAllExpiredReservations();
                } catch (Throwable ex) {
                    unexpected.add(ex);
                }
                return null;
            }));
            for (int i = 0; i < 10; i++) {
                futures.add(pool.submit((Callable<Void>) () -> {
                    try {
                        barrier.await(15, TimeUnit.SECONDS);
                        reservationService.reserveWithRetry("LOCK-SWEEP-IT", request(userId, UUID.randomUUID()));
                    } catch (BusinessException ex) {
                        unexpected.add(ex);
                    } catch (Throwable ex) {
                        unexpected.add(ex);
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(120, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(unexpected).as("sweep batch must not abort on a lock cycle").isEmpty();
        assertThat(reservationRepository.findAll().stream()
            .filter(r -> r.getCampaignId().equals(campaign.getId()))
            .filter(r -> r.getStatus() == UsageStatus.EXPIRED)).hasSize(20);
    }

    @Test
    @DisplayName("two concurrent reserves for the same order surface PROMOTION_DUPLICATE_REQUEST")
    void concurrentDuplicateOrderIsReportedAsDuplicateRequest() throws Exception {
        seedCampaign("LOCK-DUP-IT");
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        int threads = 2;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ConcurrentLinkedQueue<ReservationResponse> successes = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit((Callable<Void>) () -> {
                    try {
                        barrier.await(15, TimeUnit.SECONDS);
                        successes.add(reservationService.reserveWithRetry("LOCK-DUP-IT", request(userId, orderId)));
                    } catch (Throwable ex) {
                        failures.add(ex);
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(successes).hasSize(1);
        assertThat(failures).hasSize(1);
        assertThat(failures.peek()).isInstanceOfSatisfying(BusinessException.class, ex ->
            assertThat(ex.getErrorCode()).isEqualTo("PRO-7012"));
    }
}
