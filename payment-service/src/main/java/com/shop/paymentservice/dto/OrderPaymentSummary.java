package com.shop.paymentservice.dto;

import java.math.BigDecimal;
import java.util.UUID;

public record OrderPaymentSummary(UUID id, UUID userId, String status, BigDecimal total, String currency) {
}
