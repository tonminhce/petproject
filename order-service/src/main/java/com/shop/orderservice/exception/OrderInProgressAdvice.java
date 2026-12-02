package com.shop.orderservice.exception;

import com.shop.common.core.viewmodel.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class OrderInProgressAdvice {

    @ExceptionHandler(OrderInProgressException.class)
    public ResponseEntity<ApiResponse<Void>> handleOrderInProgress(OrderInProgressException ex,
                                                                   HttpServletRequest request) {
        return ResponseEntity.status(ex.getStatus())
            .header(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(1L, ex.getRetryAfterSeconds())))
            .body(ApiResponse.error(ex.getErrorCode(), ex.getMessage(), request.getRequestURI()));
    }
}
