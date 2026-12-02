package com.shop.paymentservice.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "shop.payment.order-lookup")
public record PaymentOrderLookupProperties(
        String orderUrl,
        long timeoutMs,
        String tokenUrl,
        String clientId,
        String clientSecret) {

    public PaymentOrderLookupProperties {
        timeoutMs = timeoutMs <= 0 ? 3000L : timeoutMs;
    }
}
