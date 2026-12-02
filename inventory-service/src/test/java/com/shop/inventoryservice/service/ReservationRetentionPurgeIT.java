package com.shop.inventoryservice.service;

import com.shop.common.core.constants.OutboxStatus;
import com.shop.inventoryservice.constant.ReservationStatus;
import com.shop.inventoryservice.entity.OutboxEvent;
import com.shop.inventoryservice.entity.Reservation;
import com.shop.inventoryservice.repository.OutboxEventRepository;
import com.shop.inventoryservice.repository.ReservationRepository;
import com.shop.inventoryservice.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ReservationRetentionPurgeIT extends AbstractIntegrationTest {

    @Autowired ReservationRepository reservationRepository;
    @Autowired ReservationCleanupScheduler cleanupScheduler;
    @Autowired OutboxEventRepository outboxEventRepository;
    @Autowired OutboxRetentionScheduler outboxRetentionScheduler;

    @Test
    void purgeRemovesOldTerminalReservationsInBatchesAndKeepsLiveRows() {
        UUID productId = UUID.randomUUID();
        Instant old = Instant.now().minus(40, ChronoUnit.DAYS);
        Instant recent = Instant.now().minus(1, ChronoUnit.DAYS);
        List<Reservation> rows = new ArrayList<>();
        for (int i = 0; i < 1200; i++) {
            rows.add(reservation(productId, ReservationStatus.RELEASED, old));
        }
        rows.add(reservation(productId, ReservationStatus.EXPIRED, old));
        rows.add(reservation(productId, ReservationStatus.COMMITTED, old));
        rows.add(reservation(productId, ReservationStatus.RELEASED, recent));
        reservationRepository.saveAll(rows);

        cleanupScheduler.purgeOldExpiredReservations();

        List<Reservation> remaining = reservationRepository.findAll().stream()
            .filter(r -> productId.equals(r.getProductId()))
            .toList();
        assertThat(remaining).hasSize(2);
        assertThat(remaining).extracting(Reservation::getStatus)
            .containsExactlyInAnyOrder(ReservationStatus.COMMITTED, ReservationStatus.RELEASED);
    }

    @Test
    void outboxRetentionPurgesOldSentEventsInBatches() {
        UUID aggregateId = UUID.randomUUID();
        Instant old = Instant.now().minus(40, ChronoUnit.DAYS);
        List<OutboxEvent> events = new ArrayList<>();
        for (int i = 0; i < 1100; i++) {
            events.add(OutboxEvent.builder()
                .eventId(UUID.randomUUID().toString())
                .aggregateType("Inventory")
                .aggregateId(aggregateId)
                .eventType("inventory.test")
                .topic("inventory.test")
                .payload("{}")
                .status(OutboxStatus.SENT)
                .retryCount(0)
                .sentAt(old)
                .build());
        }
        outboxEventRepository.saveAll(events);

        outboxRetentionScheduler.purgeOldSentEvents();

        long remaining = outboxEventRepository.findAll().stream()
            .filter(e -> aggregateId.equals(e.getAggregateId()))
            .count();
        assertThat(remaining).isZero();
    }

    private static Reservation reservation(UUID productId, ReservationStatus status, Instant createdAt) {
        return Reservation.builder()
            .productId(productId)
            .quantity(1)
            .status(status)
            .createdAt(createdAt)
            .expiresAt(createdAt.plusSeconds(900))
            .build();
    }
}
