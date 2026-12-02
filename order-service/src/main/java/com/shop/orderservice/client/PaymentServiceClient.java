package com.shop.orderservice.client;

import com.shop.common.core.viewmodel.ApiResponse;
import com.shop.common.core.viewmodel.PageResponse;
import com.shop.orderservice.config.ShopServicesProperties;
import com.shop.orderservice.dto.internal.PaymentStatusSnapshot;
import com.shop.orderservice.security.ServiceTokenProvider;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Component
@RequiredArgsConstructor
@Slf4j
public class PaymentServiceClient {

    private static final String STATUS_CAPTURED = "CAPTURED";
    private static final String STATUS_REFUNDED = "REFUNDED";
    private static final String STATUS_PARTIALLY_REFUNDED = "PARTIALLY_REFUNDED";

    private static final ParameterizedTypeReference<ApiResponse<PaymentStatusSnapshot>> SNAPSHOT_TYPE =
        new ParameterizedTypeReference<>() {};

    private static final ParameterizedTypeReference<ApiResponse<PageResponse<PaymentStatusSnapshot>>> PAGE_TYPE =
        new ParameterizedTypeReference<>() {};

    private final ShopServicesProperties props;

    @Qualifier("paymentRestClient")
    private final RestClient restClient;

    private final ServiceTokenProvider serviceTokenProvider;

    public boolean isEnabled() {
        return props.payment().isEnabled();
    }

    @CircuitBreaker(name = "paymentService")
    public Optional<PaymentStatusSnapshot> findCapturedByOrderId(UUID orderId) {
        try {
            ApiResponse<PaymentStatusSnapshot> resp = restClient.get()
                .uri("/api/v1/payments/by-order/{orderId}/captured", orderId)
                .header("Authorization", "Bearer " + serviceTokenProvider.getToken())
                .retrieve()
                .body(SNAPSHOT_TYPE);
            if (resp == null || resp.data() == null) {
                return Optional.empty();
            }
            PaymentStatusSnapshot payment = resp.data();
            return STATUS_CAPTURED.equals(payment.status()) ? Optional.of(payment) : Optional.empty();
        } catch (HttpClientErrorException.NotFound ex) {
            return Optional.empty();
        } catch (RestClientException ex) {
            log.error("Payment status lookup failed for order {} — failing closed", orderId, ex);
            return Optional.empty();
        }
    }

    public boolean isFullyRefundedByOrderId(UUID orderId) {
        if (!isEnabled()) {
            return false;
        }
        try {
            ApiResponse<PageResponse<PaymentStatusSnapshot>> resp = restClient.get()
                .uri("/api/v1/payments?orderId={orderId}&page=0&size=100", orderId)
                .header("Authorization", "Bearer " + serviceTokenProvider.getToken())
                .retrieve()
                .body(PAGE_TYPE);
            if (resp == null || resp.data() == null || resp.data().content() == null) {
                return false;
            }
            List<PaymentStatusSnapshot> payments = resp.data().content();
            boolean refunded = payments.stream().anyMatch(p -> STATUS_REFUNDED.equals(p.status()));
            boolean stillRefundable = payments.stream().anyMatch(p ->
                STATUS_CAPTURED.equals(p.status()) || STATUS_PARTIALLY_REFUNDED.equals(p.status()));
            return refunded && !stillRefundable;
        } catch (RestClientException ex) {
            log.error("Payment refund state lookup failed for order {}", orderId, ex);
            return false;
        }
    }

    @CircuitBreaker(name = "paymentService")
    public boolean refundByOrderId(UUID orderId) {
        if (!isEnabled()) {
            return true;
        }
        Optional<PaymentStatusSnapshot> captured = findCapturedByOrderId(orderId);
        if (captured.isEmpty()) {
            return false;
        }
        UUID paymentId = captured.get().id();
        try {
            restClient.post()
                .uri("/api/v1/payments/{id}/refund", paymentId)
                .header("Authorization", "Bearer " + serviceTokenProvider.getToken())
                .retrieve()
                .toBodilessEntity();
            log.info("Successfully triggered refund for payment {} on order {}", paymentId, orderId);
            return true;
        } catch (RestClientException ex) {
            log.error("Failed to trigger refund for payment {} on order {}", paymentId, orderId, ex);
            return false;
        }
    }
}
