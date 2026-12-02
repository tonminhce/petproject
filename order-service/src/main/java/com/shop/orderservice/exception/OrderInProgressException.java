package com.shop.orderservice.exception;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;

public class OrderInProgressException extends BusinessException {

    private final long retryAfterSeconds;

    public OrderInProgressException(String key, long retryAfterSeconds) {
        super(BusinessException.of(ErrorCode.ORDER_IN_PROGRESS, key));
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
