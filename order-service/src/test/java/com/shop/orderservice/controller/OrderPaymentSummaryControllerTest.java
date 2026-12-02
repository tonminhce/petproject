package com.shop.orderservice.controller;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.common.security.config.SecurityAutoConfiguration;
import com.shop.common.security.service.ServiceCallerGuard;
import com.shop.common.spring.web.exception.ApiExceptionHandler;
import com.shop.orderservice.dto.internal.OrderPaymentSummary;
import com.shop.orderservice.service.OrderPaymentSummaryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.core.authority.AuthorityUtils.createAuthorityList;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(value = OrderPaymentSummaryController.class,
    properties = {"shop.security.issuer-uri=http://localhost:9999/realms/test"})
@AutoConfigureMockMvc
@Import({ApiExceptionHandler.class, SecurityAutoConfiguration.class, ServiceCallerGuard.class})
class OrderPaymentSummaryControllerTest {

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebSecurity
    static class TestWebSecurityConfig {
    }

    @Autowired MockMvc mockMvc;
    @MockitoBean OrderPaymentSummaryService summaryService;
    @MockitoBean JwtDecoder jwtDecoder;

    private final UUID orderId = UUID.fromString("00000000-0000-0000-0000-00000000f001");
    private final UUID ownerId = UUID.fromString("00000000-0000-0000-0000-00000000f002");

    private String url() {
        return "/api/v1/orders/" + orderId + "/payment-summary";
    }

    private SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor paymentServiceClient() {
        return jwt().jwt(j -> j.subject("service-account-payment-service").claim("azp", "payment-service"))
            .authorities(createAuthorityList("ROLE_SERVICE"));
    }

    private SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor ratingServiceClient() {
        return jwt().jwt(j -> j.subject("service-account-rating-service").claim("azp", "rating-service"))
            .authorities(createAuthorityList("ROLE_SERVICE"));
    }

    private SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor customer() {
        return jwt().jwt(j -> j.subject(ownerId.toString()))
            .authorities(createAuthorityList("ROLE_USER"));
    }

    @Test
    void paymentServiceClient_readsTheOrderSummary() throws Exception {
        when(summaryService.summarize(orderId)).thenReturn(
            new OrderPaymentSummary(orderId, ownerId, "PENDING", new BigDecimal("98.00"), "VND"));

        mockMvc.perform(get(url()).with(paymentServiceClient()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data.id").value(orderId.toString()))
            .andExpect(jsonPath("$.data.userId").value(ownerId.toString()))
            .andExpect(jsonPath("$.data.status").value("PENDING"))
            .andExpect(jsonPath("$.data.total").value(98.00))
            .andExpect(jsonPath("$.data.currency").value("VND"));
    }

    @Test
    void otherServiceClient_isForbiddenBeforeTheOrderIsRead() throws Exception {
        mockMvc.perform(get(url()).with(ratingServiceClient()))
            .andExpect(status().isForbidden());

        verifyNoInteractions(summaryService);
    }

    @Test
    void customerRole_isForbiddenBeforeTheOrderIsRead() throws Exception {
        mockMvc.perform(get(url()).with(customer()))
            .andExpect(status().isForbidden());

        verifyNoInteractions(summaryService);
    }

    @Test
    void anonymousCaller_isUnauthorized() throws Exception {
        mockMvc.perform(get(url()))
            .andExpect(status().isUnauthorized());

        verifyNoInteractions(summaryService);
    }

    @Test
    void unknownOrder_returns404() throws Exception {
        when(summaryService.summarize(any(UUID.class)))
            .thenThrow(BusinessException.of(ErrorCode.ORDER_NOT_FOUND, orderId));

        mockMvc.perform(get(url()).with(paymentServiceClient()))
            .andExpect(status().isNotFound());
    }
}
