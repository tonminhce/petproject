package com.shop.paymentservice.kafka;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shop.paymentservice.service.PaymentWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.MessageHeaders;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class OrderCancellationConsumerTest {

    private static final UUID ORDER_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");

    @Mock PaymentWriter writer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void eligibilityMatrix() {
        assertThat(OrderCancellationConsumer.isRefundEligible(null)).isFalse();
        assertThat(OrderCancellationConsumer.isRefundEligible("")).isFalse();
        assertThat(OrderCancellationConsumer.isRefundEligible("PENDING")).isTrue();
        assertThat(OrderCancellationConsumer.isRefundEligible("CONFIRMED")).isTrue();
        assertThat(OrderCancellationConsumer.isRefundEligible("SHIPPED")).isFalse();
        assertThat(OrderCancellationConsumer.isRefundEligible("DELIVERED")).isFalse();
    }

    @Test
    void cancelledEventWithPendingPrevious_recordsEligibleCancellation() throws Exception {
        OrderCancellationConsumer consumer = new OrderCancellationConsumer(writer);
        Instant cancelledAt = Instant.parse("2026-12-01T10:00:00Z");

        consumer.onMessage(json("order.cancelled.v1", "PENDING", cancelledAt), new MessageHeaders(new HashMap<>()));

        verify(writer).recordOrderCancellation(ORDER_ID, "PENDING", true, cancelledAt);
    }

    @Test
    void cancelledEventWithoutPreviousStatus_recordsNotEligible() throws Exception {
        OrderCancellationConsumer consumer = new OrderCancellationConsumer(writer);

        consumer.onMessage(json("order.cancelled.v1", null, null), new MessageHeaders(new HashMap<>()));

        verify(writer).recordOrderCancellation(eq(ORDER_ID), eq(null), eq(false), any());
    }

    @Test
    void cancelledEventFromShipped_recordsNotEligible() throws Exception {
        OrderCancellationConsumer consumer = new OrderCancellationConsumer(writer);

        consumer.onMessage(json("order.cancelled.v1", "SHIPPED", null), new MessageHeaders(new HashMap<>()));

        verify(writer).recordOrderCancellation(eq(ORDER_ID), eq("SHIPPED"), eq(false), any());
    }

    @Test
    void otherEventTypes_areIgnored() throws Exception {
        OrderCancellationConsumer consumer = new OrderCancellationConsumer(writer);

        consumer.onMessage(json("order.updated.v1", "PENDING", null), new MessageHeaders(new HashMap<>()));

        verifyNoInteractions(writer);
    }

    private String json(String eventType, String previousStatus, Instant cancelledAt) throws Exception {
        Map<String, Object> payload = new HashMap<>();
        payload.put("eventId", UUID.randomUUID().toString());
        payload.put("eventType", eventType);
        payload.put("orderId", ORDER_ID.toString());
        payload.put("previousStatus", previousStatus);
        payload.put("cancelledAt", cancelledAt == null ? null : cancelledAt.toString());
        return objectMapper.writeValueAsString(payload);
    }
}
