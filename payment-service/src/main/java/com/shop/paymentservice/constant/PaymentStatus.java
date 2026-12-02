package com.shop.paymentservice.constant;

import java.util.Set;

public enum PaymentStatus {

    PENDING, CAPTURED, PARTIALLY_REFUNDED, FAILED, REFUNDED;

    public static final Set<PaymentStatus> TERMINAL_WEBHOOK_STATES = Set.of(CAPTURED, FAILED, REFUNDED);
    public static final Set<PaymentStatus> ACTIVE_ORDER_STATES = Set.of(PENDING, CAPTURED, PARTIALLY_REFUNDED, REFUNDED);
}
