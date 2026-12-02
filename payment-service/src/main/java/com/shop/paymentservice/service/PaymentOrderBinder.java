package com.shop.paymentservice.service;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.paymentservice.client.OrderLookupClient;
import com.shop.paymentservice.dto.CreatePaymentRequest;
import com.shop.paymentservice.dto.OrderPaymentSummary;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Service
@RequiredArgsConstructor
public class PaymentOrderBinder {

    private static final String PENDING = "PENDING";

    private final OrderLookupClient orderLookupClient;

    public CreatePaymentRequest bindForService(CreatePaymentRequest request) {
        OrderPaymentSummary order = requireOrder(request.orderId());
        requireMatchingAmountAndCurrency(request, order);
        return request;
    }

    public CreatePaymentRequest bindForCustomer(CreatePaymentRequest request, String subject) {
        UUID customerId = parseSubject(subject);
        OrderPaymentSummary order = requireOrder(request.orderId());
        if (!customerId.equals(order.userId())) {
            throw BusinessException.of(ErrorCode.ORDER_NOT_FOUND, request.orderId());
        }
        if (!PENDING.equals(order.status())) {
            throw BusinessException.of(ErrorCode.ORDER_INVALID_STATE, order.status());
        }
        requireMatchingAmountAndCurrency(request, order);
        return new CreatePaymentRequest(request.orderId(), order.total(), order.currency(),
                request.idempotencyKey(), customerId, request.provider());
    }

    private OrderPaymentSummary requireOrder(UUID orderId) {
        return orderLookupClient.find(orderId)
                .orElseThrow(() -> BusinessException.of(ErrorCode.ORDER_NOT_FOUND, orderId));
    }

    private static void requireMatchingAmountAndCurrency(CreatePaymentRequest request, OrderPaymentSummary order) {
        boolean amountMatches = request.amount() != null && request.amount().compareTo(order.total()) == 0;
        boolean currencyMatches = request.currency() != null && request.currency().equalsIgnoreCase(order.currency());
        if (!amountMatches || !currencyMatches) {
            throw BusinessException.of(ErrorCode.AMOUNT_MISMATCH, request.orderId());
        }
    }

    private static UUID parseSubject(String subject) {
        if (subject == null) {
            throw BusinessException.of(ErrorCode.AUTH_TOKEN_INVALID);
        }
        try {
            return UUID.fromString(subject);
        } catch (IllegalArgumentException ex) {
            throw BusinessException.of(ErrorCode.AUTH_TOKEN_INVALID);
        }
    }
}
