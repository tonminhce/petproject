package com.shop.shippingservice.service;

import com.shop.shippingservice.constant.Carrier;
import com.shop.shippingservice.entity.ShipmentCreationTask;
import com.shop.shippingservice.repository.ShipmentCreationTaskRepository;
import com.shop.shippingservice.repository.ShipmentRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ShipmentCreationWriterLeaseTest {

    @Mock ShipmentRepository shipmentRepository;
    @Mock ShipmentCreationTaskRepository taskRepository;

    @Test
    void newTaskIsLeasedByItsInlineAttemptSoTheRetrySchedulerCannotReclaimIt() {
        Instant now = Instant.parse("2026-12-02T03:00:00Z");
        when(taskRepository.saveAndFlush(any(ShipmentCreationTask.class))).thenAnswer(inv -> inv.getArgument(0));
        ShipmentCreationWriter writer = new ShipmentCreationWriter(shipmentRepository, taskRepository);

        ShipmentCreationTask task = writer.claim(UUID.randomUUID(), Carrier.MANUAL, now);

        assertThat(task.getClaimedAt()).isEqualTo(now);
        assertThat(task.getNextAttemptAt()).isEqualTo(now);
    }
}
