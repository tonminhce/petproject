package com.shop.orderservice.controller;

import com.shop.common.core.constants.ApiPaths;
import com.shop.common.core.viewmodel.ApiResponse;
import com.shop.common.security.service.ServiceCallerGuard;
import com.shop.orderservice.dto.internal.OrderPaymentSummary;
import com.shop.orderservice.service.OrderPaymentSummaryService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping(ApiPaths.ORDERS)
@RequiredArgsConstructor
public class OrderPaymentSummaryController {

    private final OrderPaymentSummaryService summaryService;
    private final ServiceCallerGuard serviceCallerGuard;

    @GetMapping("/{orderId}/payment-summary")
    @PreAuthorize("hasRole('SERVICE')")
    public ApiResponse<OrderPaymentSummary> paymentSummary(@PathVariable UUID orderId) {
        serviceCallerGuard.requireCaller("payment-service");
        return ApiResponse.ok(summaryService.summarize(orderId));
    }
}
