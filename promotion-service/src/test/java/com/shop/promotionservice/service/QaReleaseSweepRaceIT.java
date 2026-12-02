package com.shop.promotionservice.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.shop.promotionservice.constant.CampaignStatus;
import com.shop.promotionservice.constant.UsageStatus;
import com.shop.promotionservice.dto.request.ReserveRequest;
import com.shop.promotionservice.entity.Campaign;
import com.shop.promotionservice.repository.CampaignRepository;
import com.shop.promotionservice.repository.CampaignUserUsageRepository;
import com.shop.promotionservice.repository.CouponUsageReservationRepository;
import com.shop.promotionservice.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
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

// QA-only (independent review of T14). Expiry sweep (2 concurrent instances) racing release
// on reservations of the SAME campaign. Sweep order per reservation: reservation -> campaign -> user_usage.
// Release order: reservation (flush) -> campaign -> user_usage. Sweep holds campaign while claiming the next reservation.
class QaReleaseSweepRaceIT extends AbstractIntegrationTest {

    private static final int ROUNDS = 5;
    private static final int EXPIRED = 20;

    @Autowired CampaignRepository campaignRepository;
    @Autowired CouponUsageReservationRepository reservationRepository;
    @Autowired CampaignUserUsageRepository campaignUserUsageRepository;
    @Autowired ReservationRetryService reservationService;
    @Autowired ReservationCleanupScheduler cleanupScheduler;
    @Autowired JdbcTemplate jdbcTemplate;

    @Test
    void sweepRacingReleaseOnSameCampaignNeverDeadlocksAndKeepsQuotaExact() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            runRound(round);
        }
    }

    private void runRound(int round) throws Exception {
        String code = "QA-REL-SWEEP-" + round + "-" + UUID.randomUUID().toString().substring(0, 8);
        Campaign campaign = seedCampaign(code);
        List<UUID> expiredIds = new ArrayList<>();
        for (int i = 0; i < EXPIRED; i++) {
            expiredIds.add(reserve(code));
        }
        UUID liveUser = UUID.randomUUID();
        UUID liveId = reservationService.reserveWithRetry(code,
            new ReserveRequest(liveUser, UUID.randomUUID(), new BigDecimal("199.99"))).reservationId();
        jdbcTemplate.update("update coupon_usage_reservation set expires_at = now() - interval '1 minute' "
            + "where campaign_id = ? and id <> ?", campaign.getId(), liveId);

        Logger sweepLog = (Logger) LoggerFactory.getLogger(ReservationCleanupScheduler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        sweepLog.addAppender(appender);

        int parties = 2 + EXPIRED;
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
            for (UUID id : expiredIds) {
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
            .filter(e -> e.getLevel().isGreaterOrEqual(Level.ERROR))
            .map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(unexpected).as("round %d: no deadlock or lock failure surfaced to callers", round).isEmpty();
        assertThat(sweepErrors).as("round %d: no sweep batch aborted", round).isEmpty();
        for (UUID id : expiredIds) {
            UsageStatus status = reservationRepository.findById(id).orElseThrow().getStatus();
            assertThat(status).as("round %d: reservation %s terminal", round, id)
                .isIn(UsageStatus.RELEASED, UsageStatus.EXPIRED);
        }
        assertThat(reservationRepository.findById(liveId).orElseThrow().getStatus())
            .isEqualTo(UsageStatus.PENDING);
        // Exactly one decrement per terminal hold; the live hold must still count for 1 (not clamped to 0).
        assertThat(jdbcTemplate.queryForObject("select used_count from campaign where id = ?",
            Integer.class, campaign.getId())).as("round %d campaign used_count", round).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select used_count from campaign_user_usage "
            + "where campaign_id = ? and user_id = ?", Integer.class, campaign.getId(), liveUser))
            .as("round %d live user used_count", round).isEqualTo(1);
    }

    private UUID reserve(String code) {
        return reservationService.reserveWithRetry(code,
            new ReserveRequest(UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("199.99"))).reservationId();
    }

    private Campaign seedCampaign(String code) {
        Instant now = Instant.now();
        return campaignRepository.save(Campaign.builder()
            .code(code)
            .name("QA release/sweep campaign " + code)
            .discountType(DiscountCalculator.TYPE_PERCENT)
            .discountValue(new BigDecimal("10.00"))
            .startsAt(now.minusSeconds(3600))
            .endsAt(now.plusSeconds(86400))
            .perUserLimit(1000)
            .status(CampaignStatus.ACTIVE)
            .build());
    }
}
