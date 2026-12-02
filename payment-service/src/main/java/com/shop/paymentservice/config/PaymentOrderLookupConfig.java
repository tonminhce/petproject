package com.shop.paymentservice.config;

import com.shop.common.keycloak.client.KeycloakServiceTokenProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;

@Configuration
public class PaymentOrderLookupConfig {

    private static final long MAX_TOKEN_TIMEOUT_MILLIS = 2000L;

    @Bean("orderLookupRestClient")
    public RestClient orderLookupRestClient(RestClient.Builder builder, PaymentOrderLookupProperties properties) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofMillis(properties.timeoutMs()));
        requestFactory.setReadTimeout(Duration.ofMillis(properties.timeoutMs()));
        return builder
                .baseUrl(properties.orderUrl())
                .requestFactory(requestFactory)
                .defaultHeader("Accept", "application/json")
                .build();
    }

    @Bean
    public KeycloakServiceTokenProvider paymentServiceTokenProvider(RestClient.Builder builder,
                                                                    PaymentOrderLookupProperties properties) {
        Duration tokenTimeout = Duration.ofMillis(Math.min(properties.timeoutMs(), MAX_TOKEN_TIMEOUT_MILLIS));
        return new KeycloakServiceTokenProvider(builder, properties.tokenUrl(),
                properties.clientId(), properties.clientSecret(),
                tokenTimeout, tokenTimeout,
                KeycloakServiceTokenProvider.DEFAULT_REFRESH_BUDGET,
                KeycloakServiceTokenProvider.DEFAULT_MAX_ATTEMPTS);
    }
}
