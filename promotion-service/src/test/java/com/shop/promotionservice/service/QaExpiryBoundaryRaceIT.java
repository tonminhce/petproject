package com.shop.promotionservice.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.shop.common.core.exception.BusinessException;
import com.shop.promotionservice.constant.CampaignStatus;
import com.shop.promotionservice.constant.UsageStatus;
import com.shop.promotionservice.dto.request.ReserveRequest;
import com.shop.promotionservice.entity.Campaign;
import com.shop.promotionservice.repository.CampaignRepository;
import com.shop.promotionservice.repository.CouponUsageReservationRepository;
import com.shop.promotionservice.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

// QA-only (independent review of T14, round 2). Expiry boundary race: reservations whose hold
// crosses expires_at while releases, commits and two sweep instances run concurrently on ONE campaign.
// Invariant: campaign.used_count, campaign.budget_used and sum(campaign_user_usage.used_count) equal the
// PENDING+COMMITTED holds exactly (a double return or a lost return both break equality; the baseline
// keeps the counters far from the greatest(.., 0) clamp so the clamp cannot hide a double decrement).
class QaExpiryBoundaryRaceIT extends AbstractIntegrationTest {

    private static final int ROUNDS = 5;
    private static final int BASELINE = 30;
    private static final int RACING_RELEASE = 20;
    private static final int RACING_COMMIT = 20;
    private static final Set<String> ACCEPTED_BUSINESS_CODES = Set.of("PRO-7009", "PRO-7010");

    @Autowired CampaignRepository campaignRepository;
    @Autowired CouponUsageReservationRepository reservationRepository;
    @Autowired ReservationRetryService reservationService;
    @Autowired ReservationCleanupScheduler cleanupScheduler;
    @Autowired JdbcTemplate jdbcTemplate;

    @Test
    void expiryBoundaryRaceKeepsQuotaExactlyOnce() throws Exception {
        int released = 0;
        int expiredBySweepOrRelease = 0;
        for (int round = 0; round < ROUNDS; round++) {
            int[] counts = runRound(round);
            released += counts[0];
            expiredBySweepOrRelease += counts[1];
        }
        // Coverage guard: the race must have exercised both the successful release path and the expired path.
        assertThat(released).as("releases that won the boundary race and decremented").isPositive();
        assertThat(expiredBySweepOrRelease).as("holds terminalized as EXPIRED by sweep").isPositive();
    }

    /** returns {releasedFromReleaseOps, expiredFromAnyOps} */
    private int[] runRound(int round) throws Exception {
        String code = "QA-BOUNDARY-" + round + "-" + UUID.randomUUID().toString().substring(0, 8);
        Campaign campaign = seedCampaign(code);
        for (int i = 0; i < BASELINE; i++) {
            reserve(code);
        }
        List<UUID> racing = new ArrayList<>();
        for (int i = 0; i < RACING_RELEASE + RACING_COMMIT; i++) {
            UUID id = reserve(code);
            racing.add(id);
            long offsetMs = ThreadLocalRandom.current().nextLong(0, 300);
            jdbcTemplate.update("update coupon_usage_reservation set expires_at = ? where id = ?",
                Timestamp.from(Instant.now().plusMillis(offsetMs)), id);
        }

        Logger sweepLog = (Logger) LoggerFactory.getLogger(ReservationCleanupScheduler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        sweepLog.addAppender(appender);

        int parties = racing.size() + 2;
        ExecutorService pool = Executors.newFixedThreadPool(parties);
        CyclicBarrier barrier = new CyclicBarrier(parties);
        ConcurrentLinkedQueue<Throwable> unexpected = new ConcurrentLinkedQueue<>();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < racing.size(); i++) {
                UUID id = racing.get(i);
                boolean commitOp = i >= RACING_RELEASE;
                futures.add(pool.submit(() -> {
                    try {
                        barrier.await(30, TimeUnit.SECONDS);
                        Thread.sleep(ThreadLocalRandom.current().nextLong(0, 400));
                        if (commitOp) {
                            reservationService.commitWithRetry(id);
                        } else {
                            reservationService.releaseWithRetry(id);
                        }
                    } catch (BusinessException ex) {
                        if (!ACCEPTED_BUSINESS_CODES.contains(ex.getErrorCode())) {
                            unexpected.add(ex);
                        }
                    } catch (Throwable t) {
                        unexpected.add(t);
                    }
                    return null;
                }));
            }
            for (int s = 0; s < 2; s++) {
                futures.add(pool.submit(() -> {
                    try {
                        barrier.await(30, TimeUnit.SECONDS);
                        for (int k = 0; k < 4; k++) {
                            Thread.sleep(ThreadLocalRandom.current().nextLong(0, 150));
                            cleanupScheduler.releaseAllExpiredReservations();
                        }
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
        }

        Thread.sleep(500);
        cleanupScheduler.releaseAllExpiredReservations();
        sweepLog.detachAppender(appender);

        List<String> sweepErrors = appender.list.stream()
            .filter(e -> e.getLevel().isGreaterOrEqual(Level.ERROR))
            .map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(unexpected).as("round %d: no unexpected exception surfaced", round).isEmpty();
        assertThat(sweepErrors).as("round %d: no sweep batch aborted", round).isEmpty();

        int releasedFromReleaseOps = 0;
        int expired = 0;
        for (int i = 0; i < racing.size(); i++) {
            UsageStatus status = reservationRepository.findById(racing.get(i)).orElseThrow().getStatus();
            assertThat(status).as("round %d: racing hold %d must not stay PENDING after final sweep", round, i)
                .isNotEqualTo(UsageStatus.PENDING);
            if (i < RACING_RELEASE) {
                assertThat(status).as("round %d: release op must not produce COMMITTED", round)
                    .isNotEqualTo(UsageStatus.COMMITTED);
                if (status == UsageStatus.RELEASED) releasedFromReleaseOps++;
            } else {
                assertThat(status).as("round %d: commit op must not produce RELEASED", round)
                    .isNotEqualTo(UsageStatus.RELEASED);
            }
            if (status == UsageStatus.EXPIRED) expired++;
        }

        long heldCount = queryLong("select count(*) from coupon_usage_reservation where campaign_id = ? "
            + "and status in ('PENDING','COMMITTED')", campaign.getId());
        BigDecimal heldDiscount = jdbcTemplate.queryForObject("select coalesce(sum(discount_amount),0) "
            + "from coupon_usage_reservation where campaign_id = ? and status in ('PENDING','COMMITTED')",
            BigDecimal.class, campaign.getId());
        long usedCount = queryLong("select used_count from campaign where id = ?", campaign.getId());
        BigDecimal budgetUsed = jdbcTemplate.queryForObject("select budget_used from campaign where id = ?",
            BigDecimal.class, campaign.getId());
        long userSum = queryLong("select coalesce(sum(used_count),0) from campaign_user_usage where campaign_id = ?",
            campaign.getId());

        assertThat(heldCount).as("round %d: baseline holds are still PENDING", round).isGreaterThanOrEqualTo(BASELINE);
        assertThat(usedCount).as("round %d: campaign.used_count == held holds (exactly one per hold)", round)
            .isEqualTo(heldCount);
        assertThat(budgetUsed).as("round %d: campaign.budget_used == sum of held discounts", round)
            .isEqualByComparingTo(heldDiscount);
        assertThat(userSum).as("round %d: sum(campaign_user_usage.used_count) == held holds", round)
            .isEqualTo(heldCount);
        return new int[] {releasedFromReleaseOps, expired};
    }

    private long queryLong(String sql, Object... args) {
        Long value = jdbcTemplate.queryForObject(sql, Long.class, args);
        return value == null ? 0L : value;
    }

    private UUID reserve(String code) {
        return reservationService.reserveWithRetry(code,
            new ReserveRequest(UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("199.99"))).reservationId();
    }

    private Campaign seedCampaign(String code) {
        Instant now = Instant.now();
        return campaignRepository.save(Campaign.builder()
            .code(code)
            .name("QA expiry boundary campaign " + code)
            .discountType(DiscountCalculator.TYPE_PERCENT)
            .discountValue(new BigDecimal("10.00"))
            .startsAt(now.minusSeconds(3600))
            .endsAt(now.plusSeconds(86400))
            .perUserLimit(1000)
            .status(CampaignStatus.ACTIVE)
            .build());
    }
}
