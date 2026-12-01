package com.shop.orderservice.kafka;

import com.shop.common.kafka.contract.KafkaTopicContract;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.common.kafka.consumer.BaseKafkaConsumer;
import com.shop.orderservice.constant.OrderStatus;
import com.shop.orderservice.repository.OrderRepository;
import com.shop.orderservice.service.OrderService;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.MessageHeaders;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class PaymentLifecycleConsumer extends BaseKafkaConsumer<String, PaymentLifecycleEvent> {

    public static final String CAPTURED_AFTER_CANCEL_METRIC = "order_payment_captured_after_cancel_total";

    private final OrderService orderService;
    private final OrderRepository orderRepository;
    private final MeterRegistry meterRegistry;

    public PaymentLifecycleConsumer(OrderService orderService, OrderRepository orderRepository,
                                    MeterRegistry meterRegistry) {
        this.orderService = orderService;
        this.orderRepository = orderRepository;
        this.meterRegistry = meterRegistry;
    }

    @KafkaListener(
            topics = KafkaTopicContract.SHOP_PAYMENT_LIFECYCLE,
            containerFactory = "paymentListenerFactory",
            groupId = "order-service-payment-group"
    )
    public void onMessage(String rawValue, MessageHeaders headers) {
        processMessage(rawValue, headers, PaymentLifecycleEvent.class, this::handle);
    }

    private void handle(PaymentLifecycleEvent event) {
        if (event != null && "payment.captured.v1".equals(event.eventType())) {
            log.info("Processing payment.captured.v1 for orderId={}, paymentId={}", event.orderId(), event.paymentId());
            try {
                orderService.confirmOrder(event.orderId(), "system:payment-consumer", "payment-confirm-" + event.paymentId());
            } catch (BusinessException ex) {
                if (ErrorCode.ORDER_INVALID_STATE_TRANSITION.getCode().equals(ex.getErrorCode())) {
                    if (isCancelled(event.orderId())) {
                        log.warn("CAPTURED_AFTER_CANCEL orderId={} paymentId={}", event.orderId(), event.paymentId());
                        meterRegistry.counter(CAPTURED_AFTER_CANCEL_METRIC).increment();
                        return;
                    }
                    log.info("Order {} already transitioned beyond PENDING — skipping redundant payment confirmation", event.orderId());
                    return;
                }
                throw ex;
            }
        }
    }

    private boolean isCancelled(UUID orderId) {
        return orderId != null
                && orderRepository.findById(orderId).map(order -> order.getStatus() == OrderStatus.CANCELLED).orElse(false);
    }
}
