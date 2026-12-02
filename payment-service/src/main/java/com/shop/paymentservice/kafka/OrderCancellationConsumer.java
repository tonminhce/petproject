package com.shop.paymentservice.kafka;

import com.shop.common.kafka.consumer.BaseKafkaConsumer;
import com.shop.common.kafka.contract.KafkaTopicContract;
import com.shop.paymentservice.service.PaymentWriter;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.MessageHeaders;
import org.springframework.stereotype.Component;

import java.util.Set;

@Component
public class OrderCancellationConsumer extends BaseKafkaConsumer<String, OrderLifecycleEvent> {

    static final String ORDER_CANCELLED = "order.cancelled.v1";

    static final Set<String> REFUND_ELIGIBLE_PREVIOUS_STATUSES = Set.of("PENDING", "CONFIRMED");

    private final PaymentWriter writer;

    public OrderCancellationConsumer(PaymentWriter writer) {
        this.writer = writer;
    }

    @KafkaListener(
            topics = KafkaTopicContract.SHOP_ORDER_LIFECYCLE,
            containerFactory = "orderLifecycleListenerFactory",
            groupId = "payment-service-order-group"
    )
    public void onMessage(String rawValue, MessageHeaders headers) {
        processMessage(rawValue, headers, OrderLifecycleEvent.class, this::handle);
    }

    void handle(OrderLifecycleEvent event) {
        if (event == null || !ORDER_CANCELLED.equals(event.eventType()) || event.orderId() == null) {
            return;
        }
        boolean eligible = isRefundEligible(event.previousStatus());
        writer.recordOrderCancellation(event.orderId(), event.previousStatus(), eligible, event.cancelledAt());
    }

    static boolean isRefundEligible(String previousStatus) {
        return previousStatus != null && REFUND_ELIGIBLE_PREVIOUS_STATUSES.contains(previousStatus);
    }
}
