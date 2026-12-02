package com.shop.paymentservice.controller;

import com.shop.common.core.constants.ApiPaths;
import com.shop.common.core.constants.PageableConstant;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.common.core.viewmodel.ApiResponse;
import com.shop.common.core.viewmodel.PageResponse;
import com.shop.common.logging.audit.Audited;
import com.shop.common.security.service.ServiceCallerGuard;
import com.shop.paymentservice.dto.CreatePaymentRequest;
import com.shop.paymentservice.dto.PaymentResponse;
import com.shop.paymentservice.service.PaymentOrderBinder;
import com.shop.paymentservice.service.PaymentService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping(ApiPaths.PAYMENTS)
@RequiredArgsConstructor
public class PaymentController {

    private final PaymentService paymentService;
    private final ServiceCallerGuard serviceCallerGuard;
    private final PaymentOrderBinder paymentOrderBinder;

    @PostMapping
    @PreAuthorize("hasAnyRole('SERVICE','ADMIN','USER')")
    @Audited(action = "payment.create", resourceType = "payment")
    public ResponseEntity<ApiResponse<PaymentResponse>> create(@Valid @RequestBody CreatePaymentRequest request,
                                                               Authentication authentication,
                                                               @AuthenticationPrincipal Jwt jwt) {
        if (isServiceOrAdmin(authentication)) {
            serviceCallerGuard.requireCaller("order-service");
            return ResponseEntity.ok(ApiResponse.ok(paymentService.create(paymentOrderBinder.bindForService(request))));
        }
        PaymentResponse created = paymentService.create(paymentOrderBinder.bindForCustomer(request, jwt.getSubject()));
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(created));
    }

    private static boolean isServiceOrAdmin(Authentication authentication) {
        return authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(role -> "ROLE_SERVICE".equals(role) || "ROLE_ADMIN".equals(role));
    }

    @PostMapping("/{id}/capture")
    @PreAuthorize("hasAnyRole('SERVICE','ADMIN')")
    @Audited(action = "payment.capture", resourceType = "payment")
    public ApiResponse<PaymentResponse> capture(@PathVariable UUID id) {

        serviceCallerGuard.requireCaller("order-service");
        return ApiResponse.ok(paymentService.capture(id));
    }

    @PostMapping("/{id}/refund")
    @PreAuthorize("hasAnyRole('SERVICE','ADMIN')")
    @Audited(action = "payment.refund", resourceType = "payment")
    public ApiResponse<PaymentResponse> refund(@PathVariable UUID id) {

        serviceCallerGuard.requireCaller("order-service");
        return ApiResponse.ok(paymentService.refund(id));
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('SERVICE','ADMIN')")
    public ApiResponse<PageResponse<PaymentResponse>> findAllByOrderId(
            @RequestParam UUID orderId,
            @RequestParam(defaultValue = "" + PageableConstant.DEFAULT_PAGE_NUMBER) int page,
            @RequestParam(defaultValue = "" + PageableConstant.DEFAULT_PAGE_SIZE) int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(size, PageableConstant.MAX_PAGE_SIZE));
        Pageable pageable = PageRequest.of(safePage, safeSize);
        Page<PaymentResponse> result = paymentService.findAllByOrderId(orderId, pageable);
        return ApiResponse.ok(PageResponse.of(
            result.getContent(), result.getNumber(), result.getSize(), result.getTotalElements()));
    }

    @GetMapping("/by-order/{orderId}/captured")
    @PreAuthorize("hasAnyRole('SERVICE','ADMIN')")
    public ApiResponse<PaymentResponse> findCapturedByOrderId(@PathVariable UUID orderId) {
        return paymentService.findCapturedByOrderId(orderId)
                .map(ApiResponse::ok)
                .orElseThrow(() -> BusinessException.of(ErrorCode.PAYMENT_NOT_FOUND, orderId));
    }
}
