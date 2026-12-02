package com.shop.paymentservice.client;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.common.core.viewmodel.ApiResponse;
import com.shop.common.keycloak.client.KeycloakServiceTokenProvider;
import com.shop.paymentservice.dto.OrderPaymentSummary;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.util.Optional;
import java.util.UUID;

@Component
@Slf4j
public class OrderLookupClient {

    private static final ParameterizedTypeReference<ApiResponse<OrderPaymentSummary>> SUMMARY_TYPE =
            new ParameterizedTypeReference<>() {};

    private final RestClient restClient;
    private final KeycloakServiceTokenProvider tokenProvider;

    public OrderLookupClient(@Qualifier("orderLookupRestClient") RestClient restClient,
                             KeycloakServiceTokenProvider paymentServiceTokenProvider) {
        this.restClient = restClient;
        this.tokenProvider = paymentServiceTokenProvider;
    }

    public Optional<OrderPaymentSummary> find(UUID orderId) {
        try {
            ApiResponse<OrderPaymentSummary> response = restClient.get()
                    .uri("/api/v1/orders/{orderId}/payment-summary", orderId)
                    .header("Authorization", "Bearer " + tokenProvider.getToken())
                    .retrieve()
                    .body(SUMMARY_TYPE);
            return Optional.ofNullable(response).map(ApiResponse::data);
        } catch (HttpClientErrorException.NotFound ex) {
            return Optional.empty();
        } catch (RuntimeException ex) {
            log.error("Order lookup failed for order {} - failing closed", orderId, ex);
            throw BusinessException.of(ErrorCode.SERVICE_UNAVAILABLE, orderId);
        }
    }
}
