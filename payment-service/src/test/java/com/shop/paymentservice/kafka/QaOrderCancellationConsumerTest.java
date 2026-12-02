package com.shop.paymentservice.kafka;

import com.shop.paymentservice.service.PaymentWriter;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.MessageHeaders;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class QaOrderCancellationConsumerTest {

    private static final UUID ORDER = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final Instant AT = Instant.parse("2026-12-01T10:00:00Z");

    @Test
    void absentPreviousStatus_isRecordedAsNotEligible() {
        PaymentWriter writer = mock(PaymentWriter.class);
        new OrderCancellationConsumer(writer).handle(new OrderLifecycleEvent("order.cancelled.v1", ORDER, null, AT));
        verify(writer).recordOrderCancellation(ORDER, null, false, AT);
    }

    @Test
    void shippedPreviousStatus_isRecordedAsNotEligible() {
        PaymentWriter writer = mock(PaymentWriter.class);
        new OrderCancellationConsumer(writer).handle(new OrderLifecycleEvent("order.cancelled.v1", ORDER, "SHIPPED", AT));
        verify(writer).recordOrderCancellation(ORDER, "SHIPPED", false, AT);
    }

    @Test
    void pendingAndConfirmed_areEligible() {
        PaymentWriter writer = mock(PaymentWriter.class);
        OrderCancellationConsumer consumer = new OrderCancellationConsumer(writer);
        consumer.handle(new OrderLifecycleEvent("order.cancelled.v1", ORDER, "PENDING", AT));
        consumer.handle(new OrderLifecycleEvent("order.cancelled.v1", ORDER, "CONFIRMED", AT));
        verify(writer).recordOrderCancellation(ORDER, "PENDING", true, AT);
        verify(writer).recordOrderCancellation(ORDER, "CONFIRMED", true, AT);
    }

    @Test
    void otherEventTypes_areIgnored() {
        PaymentWriter writer = mock(PaymentWriter.class);
        new OrderCancellationConsumer(writer).handle(new OrderLifecycleEvent("order.created.v1", ORDER, "PENDING", AT));
        verifyNoInteractions(writer);
    }

    @Test
    void rawWireJsonWithoutPreviousStatus_decodesAndIsRecordedAsNotEligible() {
        PaymentWriter writer = mock(PaymentWriter.class);
        String raw = "{\"eventId\":\"e-1\",\"eventType\":\"order.cancelled.v1\",\"occurredAt\":\"2026-12-01T10:00:00Z\","
                + "\"orderId\":\"" + ORDER + "\",\"cancelledAt\":\"2026-12-01T10:00:00Z\",\"refunded\":false}";
        new OrderCancellationConsumer(writer).onMessage(raw, new MessageHeaders(Map.of()));
        verify(writer).recordOrderCancellation(ORDER, null, false, AT);
    }
}
