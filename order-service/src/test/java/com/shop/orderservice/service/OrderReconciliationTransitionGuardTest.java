package com.shop.orderservice.service;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.orderservice.client.InventoryServiceClient;
import com.shop.orderservice.client.PromotionServiceClient;
import com.shop.orderservice.constant.OrderStatus;
import com.shop.orderservice.dto.internal.ReservationStateResponse;
import com.shop.orderservice.entity.Order;
import com.shop.orderservice.entity.OrderItem;
import com.shop.orderservice.repository.OrderItemRepository;
import com.shop.orderservice.repository.OrderRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderReconciliationTransitionGuardTest {

    @Mock OrderRepository orderRepository;
    @Mock OrderItemRepository orderItemRepository;
    @Mock PromotionServiceClient promotionClient;
    @Mock InventoryServiceClient inventoryClient;
    @Mock OrderEventPublisher eventPublisher;
    @Mock OrderStatusService orderStatusService;

    @Test
    void autoConfirmIsRejectedWhenTheTransitionMapForbidsIt() {
        UUID orderId = UUID.randomUUID();
        UUID reservationId = UUID.randomUUID();
        Order order = Order.builder().id(orderId).status(OrderStatus.PENDING).build();
        when(orderRepository.findByStatusAndCreatedAtBefore(eq(OrderStatus.PENDING), any(), any(PageRequest.class)))
            .thenReturn(List.of(order));
        when(orderItemRepository.findByOrderId(orderId))
            .thenReturn(List.of(OrderItem.builder().id(UUID.randomUUID()).orderId(orderId)
                .reservationId(reservationId).build()));
        when(inventoryClient.getReservationState(reservationId))
            .thenReturn(new ReservationStateResponse("COMMITTED"));
        doThrow(BusinessException.of(ErrorCode.ORDER_INVALID_STATE_TRANSITION, "PENDING", "CONFIRMED"))
            .when(orderStatusService).validateTransition(OrderStatus.PENDING, OrderStatus.CONFIRMED);

        OrderReconciliationScheduler scheduler = new OrderReconciliationScheduler(
            orderRepository, orderItemRepository, promotionClient, inventoryClient,
            eventPublisher, new OrderConfirmMetrics(new SimpleMeterRegistry()),
            new TransactionTemplate(mock(PlatformTransactionManager.class)),
            orderStatusService, 30L, 50, 10_000L);

        scheduler.reconcileStuckOrders();

        verify(orderStatusService).validateTransition(OrderStatus.PENDING, OrderStatus.CONFIRMED);
        verify(orderRepository, never()).save(any());
        verify(eventPublisher, never()).publishStatusChanged(any());
    }
}
