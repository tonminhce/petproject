package com.shop.orderservice.kafka;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.orderservice.constant.OrderStatus;
import com.shop.orderservice.entity.Order;
import com.shop.orderservice.repository.OrderRepository;
import com.shop.orderservice.service.OrderService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.MessageHeaders;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentLifecycleCapturedAfterCancelTest {

    private static final UUID ORDER_ID = UUID.fromString("55555555-5555-5555-5555-555555555555");
    private static final UUID PAYMENT_ID = UUID.fromString("66666666-6666-6666-6666-666666666666");

    @Mock OrderService orderService;
    @Mock OrderRepository orderRepository;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void capturedOnCancelledOrder_warnsAndIncrementsCounterWithoutRethrow() throws Exception {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        PaymentLifecycleConsumer consumer = new PaymentLifecycleConsumer(orderService, orderRepository, meters);
        when(orderService.confirmOrder(any(), anyString(), anyString()))
                .thenThrow(BusinessException.of(ErrorCode.ORDER_INVALID_STATE_TRANSITION, "CANCELLED", "CONFIRMED"));
        Order cancelled = mock(Order.class);
        when(cancelled.getStatus()).thenReturn(OrderStatus.CANCELLED);
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(cancelled));

        assertThatCode(() -> consumer.onMessage(captured(), new MessageHeaders(new HashMap<>())))
                .doesNotThrowAnyException();
        assertThat(meters.get(PaymentLifecycleConsumer.CAPTURED_AFTER_CANCEL_METRIC).counter().count()).isEqualTo(1.0);
    }

    @Test
    void capturedOnNonCancelledOrder_doesNotIncrementCounter() throws Exception {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        PaymentLifecycleConsumer consumer = new PaymentLifecycleConsumer(orderService, orderRepository, meters);
        when(orderService.confirmOrder(any(), anyString(), anyString()))
                .thenThrow(BusinessException.of(ErrorCode.ORDER_INVALID_STATE_TRANSITION, "SHIPPED", "CONFIRMED"));
        Order shipped = mock(Order.class);
        when(shipped.getStatus()).thenReturn(OrderStatus.SHIPPED);
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(shipped));

        consumer.onMessage(captured(), new MessageHeaders(new HashMap<>()));

        assertThat(meters.find(PaymentLifecycleConsumer.CAPTURED_AFTER_CANCEL_METRIC).counter()).isNull();
    }

    private String captured() throws Exception {
        Map<String, Object> payload = new HashMap<>();
        payload.put("eventId", "evt-1");
        payload.put("eventType", "payment.captured.v1");
        payload.put("occurredAt", "2026-12-01T10:00:00Z");
        payload.put("orderId", ORDER_ID.toString());
        payload.put("paymentId", PAYMENT_ID.toString());
        payload.put("amount", BigDecimal.TEN);
        payload.put("currency", "USD");
        payload.put("status", "CAPTURED");
        payload.put("previousStatus", "PENDING");
        return objectMapper.writeValueAsString(payload);
    }
}
