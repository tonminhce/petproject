package com.shop.paymentservice.kafka;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.UUID;

@JsonIgnoreProperties(ignoreUnknown = true)
public record OrderLifecycleEvent(
        String eventType,
        UUID orderId,
        String previousStatus,
        Instant cancelledAt) {
}
