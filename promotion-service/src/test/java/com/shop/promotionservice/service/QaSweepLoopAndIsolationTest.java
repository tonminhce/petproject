package com.shop.promotionservice.service;

import com.shop.promotionservice.constant.UsageStatus;
import com.shop.promotionservice.entity.Campaign;
import com.shop.promotionservice.entity.CouponUsageReservation;
import com.shop.promotionservice.repository.CampaignRepository;
import com.shop.promotionservice.repository.CampaignUserUsageRepository;
import com.shop.promotionservice.repository.CouponUsageReservationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
@ExtendWith(MockitoExtension.class)
class QaSweepLoopAndIsolationTest {

    @Mock CouponUsageReservationRepository reservationRepository;
    @Mock CampaignRepository campaignRepository;
    @Mock CampaignUserUsageRepository campaignUserUsageRepository;
    @Mock PromotionEventPublisher eventPublisher;

    private ReservationCleanupScheduler scheduler;

    @BeforeEach
    void setUp() {
        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition d) {
                return new SimpleTransactionStatus(true);
            }
            @Override public void commit(TransactionStatus s) { }
            @Override public void rollback(TransactionStatus s) { }
        };
        scheduler = new ReservationCleanupScheduler(reservationRepository, campaignRepository,
            campaignUserUsageRepository, eventPublisher, txManager);
        ReflectionTestUtils.setField(scheduler, "batchSize", 500);
        ReflectionTestUtils.setField(scheduler, "retentionDays", 30);
    }

    private CouponUsageReservation pending() {
        return CouponUsageReservation.builder()
            .id(UUID.randomUUID()).campaignId(UUID.randomUUID()).userId(UUID.randomUUID())
            .orderId(UUID.randomUUID()).orderAmount(BigDecimal.TEN).discountAmount(BigDecimal.ONE)
            .status(UsageStatus.PENDING)
            .expiresAt(Instant.now().minusSeconds(60)).reservedAt(Instant.now().minusSeconds(960))
            .build();
    }

    @Test
    void zeroProgressBatchStopsTheSweep() {
        CouponUsageReservation stuck = pending();
        AtomicInteger polls = new AtomicInteger();
        when(reservationRepository.findByStatusAndExpiresAtBefore(
                eq(UsageStatus.PENDING), any(Instant.class), eq(PageRequest.of(0, 500))))
            .thenAnswer(inv -> {
                if (polls.incrementAndGet() > 1000) {
                    throw new IllegalStateException("QA abort after 1000 polls: sweep never terminated by itself");
                }
                return List.of(stuck);
            });
        when(reservationRepository.claimForExpiry(any(UUID.class), any(), any(), any(Instant.class))).thenReturn(0);

        scheduler.releaseAllExpiredReservations();

        assertThat(polls.get()).isEqualTo(1);
    }

    @Test
    void nonLockFailureOnOneReservationDoesNotBlockTheRest() {
        CouponUsageReservation poison = pending();
        CouponUsageReservation healthy = pending();
        when(reservationRepository.findByStatusAndExpiresAtBefore(
                eq(UsageStatus.PENDING), any(Instant.class), eq(PageRequest.of(0, 500))))
            .thenReturn(List.of(poison, healthy))
            .thenReturn(List.of());
        when(reservationRepository.claimForExpiry(eq(poison.getId()), any(), any(), any(Instant.class))).thenReturn(1);
        Campaign c = Campaign.builder().id(poison.getCampaignId()).build();
        when(campaignRepository.findById(poison.getCampaignId())).thenReturn(Optional.of(c));
        doThrow(new IllegalStateException("outbox insert failed for one campaign"))
            .when(eventPublisher).publishReleased(any(), eq(poison), anyString());

        scheduler.releaseAllExpiredReservations();

        verify(reservationRepository).claimForExpiry(eq(healthy.getId()), any(), any(), any(Instant.class));
    }
}
