package com.shop.paymentservice.controller;

import com.shop.common.security.config.SecurityAutoConfiguration;
import com.shop.common.security.service.ServiceCallerGuard;
import com.shop.common.spring.web.exception.ApiExceptionHandler;
import com.shop.paymentservice.client.OrderLookupClient;
import com.shop.paymentservice.constant.PaymentStatus;
import com.shop.paymentservice.dto.CreatePaymentRequest;
import com.shop.paymentservice.dto.OrderPaymentSummary;
import com.shop.paymentservice.dto.PaymentResponse;
import com.shop.paymentservice.entity.Payment;
import com.shop.paymentservice.service.PaymentOrderBinder;
import com.shop.paymentservice.service.PaymentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.core.authority.AuthorityUtils.createAuthorityList;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(value = PaymentController.class,
    properties = {"shop.security.issuer-uri=http://localhost:9999/realms/test"})
@AutoConfigureMockMvc
@Import({ApiExceptionHandler.class, SecurityAutoConfiguration.class, ServiceCallerGuard.class, PaymentOrderBinder.class})
class PaymentCreateOrderBindingTest {

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebSecurity
    static class TestWebSecurityConfig {
    }

    @Autowired MockMvc mockMvc;
    @MockitoBean PaymentService paymentService;
    @MockitoBean OrderLookupClient orderLookupClient;
    @MockitoBean JwtDecoder jwtDecoder;

    private static final UUID ORDER_ID = UUID.fromString("00000000-0000-0000-0000-00000000e001");
    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-00000000e002");
    private static final UUID OTHER = UUID.fromString("00000000-0000-0000-0000-00000000e003");
    private static final String IDEMPOTENCY_KEY = "idem-e001";

    private OrderPaymentSummary order(UUID owner, String status, String total, String currency) {
        return new OrderPaymentSummary(ORDER_ID, owner, status, new BigDecimal(total), currency);
    }

    private String body(String amount, String currency, UUID bodyUserId) {
        String user = bodyUserId == null ? "" : ",\"userId\":\"" + bodyUserId + "\"";
        return """
            {"orderId":"%s","amount":%s,"currency":"%s","idempotencyKey":"%s"%s}"""
            .formatted(ORDER_ID, amount, currency, IDEMPOTENCY_KEY, user);
    }

    private SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor customer(UUID subject) {
        return SecurityMockMvcRequestPostProcessors.jwt()
            .jwt(j -> j.subject(subject.toString()))
            .authorities(createAuthorityList("ROLE_USER"));
    }

    private SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor orderService() {
        return SecurityMockMvcRequestPostProcessors.jwt()
            .jwt(j -> j.subject("service-account-order-service").claim("azp", "order-service"))
            .authorities(createAuthorityList("ROLE_SERVICE"));
    }

    private PaymentResponse pendingPayment() {
        return PaymentResponse.from(Payment.builder()
            .id(UUID.fromString("00000000-0000-0000-0000-00000000e004"))
            .orderId(ORDER_ID)
            .userId(OWNER)
            .amount(new BigDecimal("98.00"))
            .currency("USD")
            .status(PaymentStatus.PENDING)
            .provider("mock")
            .idempotencyKey(IDEMPOTENCY_KEY)
            .build());
    }

    @Test
    void customer_ownPendingOrder_returns201WithTheOrderTotalAndTheJwtSubject() throws Exception {
        when(orderLookupClient.find(ORDER_ID)).thenReturn(Optional.of(order(OWNER, "PENDING", "98.00", "USD")));
        when(paymentService.create(any(CreatePaymentRequest.class))).thenReturn(pendingPayment());

        mockMvc.perform(post("/api/v1/payments")
                .with(customer(OWNER))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("98.00", "USD", OTHER)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data.amount").value(98.00))
            .andExpect(jsonPath("$.data.currency").value("USD"))
            .andExpect(jsonPath("$.data.status").value("PENDING"));

        verify(paymentService).create(new CreatePaymentRequest(
            ORDER_ID, new BigDecimal("98.00"), "USD", IDEMPOTENCY_KEY, OWNER, null));
    }

    @Test
    void customer_otherUsersOrder_returns404AndCreatesNothing() throws Exception {
        when(orderLookupClient.find(ORDER_ID)).thenReturn(Optional.of(order(OTHER, "PENDING", "98.00", "USD")));

        mockMvc.perform(post("/api/v1/payments")
                .with(customer(OWNER))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("98.00", "USD", null)))
            .andExpect(status().isNotFound());

        verify(paymentService, never()).create(any(CreatePaymentRequest.class));
    }

    @Test
    void customer_unknownOrder_returns404AndCreatesNothing() throws Exception {
        when(orderLookupClient.find(ORDER_ID)).thenReturn(Optional.empty());

        mockMvc.perform(post("/api/v1/payments")
                .with(customer(OWNER))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("98.00", "USD", null)))
            .andExpect(status().isNotFound());

        verify(paymentService, never()).create(any(CreatePaymentRequest.class));
    }

    @Test
    void customer_nonPendingOrder_returns409AndCreatesNothing() throws Exception {
        when(orderLookupClient.find(ORDER_ID)).thenReturn(Optional.of(order(OWNER, "CONFIRMED", "98.00", "USD")));

        mockMvc.perform(post("/api/v1/payments")
                .with(customer(OWNER))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("98.00", "USD", null)))
            .andExpect(status().isConflict());

        verify(paymentService, never()).create(any(CreatePaymentRequest.class));
    }

    @Test
    void customer_tamperedAmount_returns400AndCreatesNothing() throws Exception {
        when(orderLookupClient.find(ORDER_ID)).thenReturn(Optional.of(order(OWNER, "PENDING", "98.00", "USD")));

        mockMvc.perform(post("/api/v1/payments")
                .with(customer(OWNER))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("1.00", "USD", null)))
            .andExpect(status().isBadRequest());

        verify(paymentService, never()).create(any(CreatePaymentRequest.class));
    }

    @Test
    void customer_mismatchedCurrency_returns400AndCreatesNothing() throws Exception {
        when(orderLookupClient.find(ORDER_ID)).thenReturn(Optional.of(order(OWNER, "PENDING", "98.00", "USD")));

        mockMvc.perform(post("/api/v1/payments")
                .with(customer(OWNER))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("98.00", "EUR", null)))
            .andExpect(status().isBadRequest());

        verify(paymentService, never()).create(any(CreatePaymentRequest.class));
    }

    @Test
    void serviceCaller_tamperedAmount_returns400AndCreatesNothing() throws Exception {
        when(orderLookupClient.find(ORDER_ID)).thenReturn(Optional.of(order(OWNER, "PENDING", "98.00", "USD")));

        mockMvc.perform(post("/api/v1/payments")
                .with(orderService())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("1.00", "USD", null)))
            .andExpect(status().isBadRequest());

        verify(paymentService, never()).create(any(CreatePaymentRequest.class));
    }
}
