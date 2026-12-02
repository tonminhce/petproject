package com.shop.orderservice.service;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.orderservice.dto.internal.OrderPaymentSummary;
import com.shop.orderservice.entity.Order;
import com.shop.orderservice.repository.OrderRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class OrderPaymentSummaryService {

    private final OrderRepository orderRepository;
    private final String currency;

    public OrderPaymentSummaryService(OrderRepository orderRepository,
                                      @Value("${order.currency:VND}") String currency) {
        this.orderRepository = orderRepository;
        this.currency = currency;
    }

    @Transactional(readOnly = true)
    public OrderPaymentSummary summarize(UUID orderId) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> BusinessException.of(ErrorCode.ORDER_NOT_FOUND, orderId));
        return new OrderPaymentSummary(order.getId(), order.getUserId(), order.getStatus().name(),
                order.getTotal(), currency);
    }
}
