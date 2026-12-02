package com.shop.orderservice.dto.internal;

import java.math.BigDecimal;
import java.util.UUID;

public record OrderPaymentSummary(UUID id, UUID userId, String status, BigDecimal total, String currency) {
}
