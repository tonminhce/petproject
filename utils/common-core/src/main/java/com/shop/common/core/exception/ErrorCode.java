package com.shop.common.core.exception;

import org.springframework.http.HttpStatus;

public enum ErrorCode implements ErrorCatalog {

    BAD_REQUEST("ERR-0400", "error.bad.request", HttpStatus.BAD_REQUEST),
    UNAUTHORIZED("ERR-0401", "error.unauthorized", HttpStatus.UNAUTHORIZED),
    FORBIDDEN("ERR-0403", "error.forbidden", HttpStatus.FORBIDDEN),
    NOT_FOUND("ERR-0404", "error.not.found", HttpStatus.NOT_FOUND),
    METHOD_NOT_ALLOWED("ERR-0405", "error.method.not.allowed", HttpStatus.METHOD_NOT_ALLOWED),
    NOT_ACCEPTABLE("ERR-0406", "error.not.acceptable", HttpStatus.NOT_ACCEPTABLE),
    CONFLICT("ERR-0409", "error.conflict", HttpStatus.CONFLICT),
    UNSUPPORTED_MEDIA_TYPE("ERR-0415", "error.unsupported.media.type", HttpStatus.UNSUPPORTED_MEDIA_TYPE),
    UNPROCESSABLE_ENTITY("ERR-0422", "error.unprocessable.entity", HttpStatus.UNPROCESSABLE_ENTITY),
    VALIDATION_FAILED("ERR-0422-V", "error.validation.failed", HttpStatus.BAD_REQUEST),
    TOO_MANY_REQUESTS("ERR-0429", "error.too.many.requests", HttpStatus.TOO_MANY_REQUESTS),
    PAYLOAD_TOO_LARGE("ERR-0413", "error.payload.too.large", HttpStatus.PAYLOAD_TOO_LARGE),
    INTERNAL_SERVER_ERROR("ERR-0500", "error.internal.server", HttpStatus.INTERNAL_SERVER_ERROR),
    SERVICE_UNAVAILABLE("ERR-0503", "error.service.unavailable", HttpStatus.SERVICE_UNAVAILABLE),
    GATEWAY_TIMEOUT("ERR-0504", "error.gateway.timeout", HttpStatus.GATEWAY_TIMEOUT),
    ACCESS_DENIED("ERR-0403-A", "access.denied", HttpStatus.FORBIDDEN),

    AUTH_TOKEN_INVALID("AUTH-1001", "auth.token.invalid", HttpStatus.UNAUTHORIZED),
    AUTH_TOKEN_EXPIRED("AUTH-1002", "auth.token.expired", HttpStatus.UNAUTHORIZED),
    AUTH_USERNAME_EXISTS("AUTH-1003", "auth.username.exists", HttpStatus.CONFLICT),
    AUTH_EMAIL_EXISTS("AUTH-1004", "auth.email.exists", HttpStatus.CONFLICT),
    AUTH_PHONE_EXISTS("AUTH-1005", "auth.phone.exists", HttpStatus.CONFLICT),
    AUTH_USER_NOT_FOUND("AUTH-1006", "auth.user.not.found", HttpStatus.NOT_FOUND),
    AUTH_ROLE_NOT_FOUND("AUTH-1007", "auth.role.not.found", HttpStatus.NOT_FOUND),
    AUTH_PASSWORD_MANAGED_BY_KEYCLOAK("AUTH-1008", "auth.password.managed.by.keycloak", HttpStatus.BAD_REQUEST),
    AUTH_INVALID_CREDENTIALS("AUTH-1009", "auth.invalid.credentials", HttpStatus.UNAUTHORIZED),
    AUTH_EMAIL_SEND_FAILED("AUTH-1010", "auth.email.send.failed", HttpStatus.SERVICE_UNAVAILABLE),
    AUTH_USER_KEYCLOAK_ACCOUNT_MISSING("AUTH-1011", "auth.user.keycloak.account.missing", HttpStatus.CONFLICT),
    AUDIT_ACTOR_UNAVAILABLE("AUD-9001", "audit.actor.unavailable", HttpStatus.INTERNAL_SERVER_ERROR),

    PRODUCT_NOT_FOUND("PRD-2001", "product.not.found", HttpStatus.NOT_FOUND),
    PRODUCT_NAME_EXISTS("PRD-2002", "product.name.exists", HttpStatus.CONFLICT),
    CATEGORY_NOT_FOUND("PRD-2003", "category.not.found", HttpStatus.NOT_FOUND),
    PRODUCT_SLUG_EXISTS("PRD-2004", "product.slug.exists", HttpStatus.CONFLICT),
    PRODUCT_SKU_EXISTS("PRD-2005", "product.sku.exists", HttpStatus.CONFLICT),
    BRAND_NOT_FOUND("PRD-2006", "brand.not.found", HttpStatus.NOT_FOUND),
    BRAND_SLUG_EXISTS("PRD-2007", "brand.slug.exists", HttpStatus.CONFLICT),
    CATEGORY_SLUG_EXISTS("PRD-2008", "category.slug.exists", HttpStatus.CONFLICT),
    CATEGORY_CYCLE_DETECTED("PRD-2009", "category.cycle.detected", HttpStatus.CONFLICT),
    PRODUCT_IN_USE("PRD-2010", "product.in.use", HttpStatus.CONFLICT),
    PRODUCT_REFERENCE_CHECK_UNAVAILABLE("PRD-2011", "product.reference.check.unavailable",
            HttpStatus.SERVICE_UNAVAILABLE),
    PRODUCT_CONCURRENT_MODIFICATION("PRD-2012", "product.concurrent.modification", HttpStatus.CONFLICT),

    WAREHOUSE_NOT_FOUND("INV-3001", "warehouse.not.found", HttpStatus.NOT_FOUND),
    STOCK_INSUFFICIENT("INV-3002", "stock.insufficient", HttpStatus.CONFLICT),
    RESERVATION_NOT_FOUND("INV-3003", "reservation.not.found", HttpStatus.NOT_FOUND),
    RESERVATION_EXPIRED("INV-3004", "reservation.expired", HttpStatus.CONFLICT),
    RESERVATION_INVALID_STATE("INV-3005", "reservation.invalid.state", HttpStatus.CONFLICT),
    INVENTORY_ALREADY_EXISTS("INV-3006", "inventory.already.exists", HttpStatus.CONFLICT),
    INVENTORY_VERSION_CONFLICT("INV-3007", "inventory.version.conflict", HttpStatus.CONFLICT),
    INVENTORY_NOT_FOUND("INV-3008", "inventory.not.found", HttpStatus.NOT_FOUND),
    INVENTORY_IN_USE("INV-3009", "inventory.in.use", HttpStatus.CONFLICT),

    ORDER_NOT_FOUND("ORD-4001", "order.not.found", HttpStatus.NOT_FOUND),
    CART_NOT_FOUND("ORD-4002", "cart.not.found", HttpStatus.NOT_FOUND),

    PAYMENT_FAILED("PAY-5001", "payment.failed", HttpStatus.BAD_REQUEST),
    PAYMENT_NOT_FOUND("PAY-5002", "payment.not.found", HttpStatus.NOT_FOUND),

    FAVOURITE_NOT_FOUND("FAV-6001", "favourite.not.found", HttpStatus.NOT_FOUND),
    FAVOURITE_ALREADY_EXISTS("FAV-6002", "favourite.already.exists", HttpStatus.CONFLICT),
    FAVOURITE_PRODUCT_NOT_FOUND("FAV-6003", "favourite.product.not.found", HttpStatus.NOT_FOUND),

    ORDER_INVALID_STATE("ORD-4003", "order.invalid.state", HttpStatus.CONFLICT),
    ORDER_INVALID_STATE_TRANSITION("ORD-4004", "order.invalid.transition", HttpStatus.CONFLICT),
    CART_EMPTY("ORD-4005", "cart.empty", HttpStatus.CONFLICT),
    CART_ITEM_NOT_FOUND("ORD-4006", "cart.item.not.found", HttpStatus.NOT_FOUND),
    ORDER_RESERVATION_FAILED("ORD-4007", "order.reservation.failed", HttpStatus.CONFLICT),
    ORDER_PROMOTION_INVALID("ORD-4008", "order.promotion.invalid", HttpStatus.BAD_REQUEST),
    ORDER_TAX_CALCULATION_FAILED("ORD-4009", "order.tax.calculation.failed", HttpStatus.BAD_REQUEST),
    ORDER_DUPLICATE_REQUEST("ORD-4010", "order.duplicate.request", HttpStatus.CONFLICT),
    ORDER_IN_PROGRESS("ORD-4013", "order.in_progress", HttpStatus.CONFLICT),
    CONFIRM_COMMIT_FAILED("ORD-4011", "order.confirm.commit.failed", HttpStatus.CONFLICT),
    CAMPAIGN_NOT_FOUND("PRO-7001", "promotion.campaign.not.found", HttpStatus.NOT_FOUND),
    CAMPAIGN_ALREADY_EXISTS("PRO-7002", "promotion.campaign.already.exists", HttpStatus.CONFLICT),
    CAMPAIGN_IN_USE("PRO-7003", "promotion.campaign.in.use", HttpStatus.CONFLICT),
    CAMPAIGN_NOT_ACTIVE("PRO-7004", "promotion.campaign.not.active", HttpStatus.CONFLICT),
    MIN_ORDER_AMOUNT_NOT_MET("PRO-7005", "promotion.min.order.amount.not.met", HttpStatus.BAD_REQUEST),
    PER_USER_LIMIT_EXCEEDED("PRO-7006", "promotion.per.user.limit.exceeded", HttpStatus.CONFLICT),
    BUDGET_EXHAUSTED("PRO-7007", "promotion.budget.exhausted", HttpStatus.CONFLICT),
    PROMOTION_RESERVATION_NOT_FOUND("PRO-7008", "promotion.reservation.not.found", HttpStatus.NOT_FOUND),
    PROMOTION_RESERVATION_EXPIRED("PRO-7009", "promotion.reservation.expired", HttpStatus.CONFLICT),
    PROMOTION_RESERVATION_INVALID_STATE("PRO-7010", "promotion.reservation.invalid.state", HttpStatus.CONFLICT),
    PROMOTION_RESERVATION_VERSION_CONFLICT("PRO-7011", "promotion.reservation.version.conflict", HttpStatus.CONFLICT),
    PROMOTION_DUPLICATE_REQUEST("PRO-7012", "promotion.duplicate.request", HttpStatus.CONFLICT),
    TAX_CLASS_NOT_FOUND("TAX-8001", "tax.class.not_found", HttpStatus.NOT_FOUND),
    NO_MATCHING_RATE("TAX-8002", "tax.rate.no_match", HttpStatus.NOT_FOUND),
    DUPLICATE_TAX_RATE("TAX-8003", "tax.rate.duplicate", HttpStatus.CONFLICT),
    TAX_CLASS_IN_USE("TAX-8004", "tax.class.in_use", HttpStatus.CONFLICT),
    TAX_RATE_NOT_FOUND("TAX-8005", "tax.rate.not_found", HttpStatus.NOT_FOUND),

    NOTIFICATION_NOT_FOUND("NTF-9001", "notification.not_found", HttpStatus.NOT_FOUND),

    PAYMENT_DUPLICATE_REQUEST("PAY-5003", "payment.duplicate_request", HttpStatus.CONFLICT),
    PAYMENT_INVALID_STATE("PAY-5004", "payment.invalid_state", HttpStatus.CONFLICT),
    WEBHOOK_SIGNATURE_INVALID("PAY-5005", "payment.webhook_signature_invalid", HttpStatus.UNAUTHORIZED),
    REFUND_INVALID_STATE("PAY-5006", "payment.refund_invalid_state", HttpStatus.CONFLICT),
    AMOUNT_MISMATCH("PAY-5007", "payment.amount_mismatch", HttpStatus.BAD_REQUEST),
    PAYMENT_PROVIDER_REJECTED("PAY-5008", "payment.provider_rejected", HttpStatus.BAD_GATEWAY),
    REFUND_IN_PROGRESS("PAY-5009", "payment.refund_in_progress", HttpStatus.CONFLICT),
    PAYMENT_ALREADY_EXISTS("PAY-5010", "payment.already_exists", HttpStatus.CONFLICT),

    SHIPMENT_NOT_FOUND("SHP-10001", "shipping.not_found", HttpStatus.NOT_FOUND),
    SHIPMENT_DUPLICATE("SHP-10002", "shipping.duplicate", HttpStatus.CONFLICT),
    SHIPMENT_INVALID_TRANSITION("SHP-10003", "shipping.invalid_transition", HttpStatus.CONFLICT),
    SHIPPING_WEBHOOK_SIGNATURE_INVALID("SHP-10004", "shipping.webhook_signature_invalid", HttpStatus.UNAUTHORIZED),
    TRACKING_REQUIRED("SHP-10005", "shipping.tracking_required", HttpStatus.BAD_REQUEST),
    CARRIER_NOT_CONFIGURED("SHP-10006", "shipping.carrier_not_configured", HttpStatus.CONFLICT),
    ORDER_PAYMENT_NOT_CAPTURED("ORD-4012", "order.payment.not_captured", HttpStatus.CONFLICT),

    RATING_NOT_ELIGIBLE("RTG-11001", "rating.not_eligible", HttpStatus.FORBIDDEN),
    RATING_NOT_FOUND("RTG-11002", "rating.not_found", HttpStatus.NOT_FOUND),
    RATING_ALREADY_HIDDEN("RTG-11003", "rating.already_hidden", HttpStatus.CONFLICT),
    RATING_NOT_HIDDEN("RTG-11004", "rating.not_hidden", HttpStatus.CONFLICT),
    RATING_ALREADY_EXISTS("RTG-11005", "rating.already_exists", HttpStatus.CONFLICT),

    SEARCH_REINDEX_IN_PROGRESS("SRH-12001", "search.reindex_in_progress", HttpStatus.CONFLICT),
    SEARCH_REINDEX_CLEANUP_FAILED("SRH-12005", "search.reindex_cleanup_failed", HttpStatus.SERVICE_UNAVAILABLE),
    SEARCH_QUERY_FAILED("SRH-12002", "search.query_failed", HttpStatus.SERVICE_UNAVAILABLE),
    SEARCH_INDEX_FAILED("SRH-12003", "search.index_failed", HttpStatus.SERVICE_UNAVAILABLE),
    SEARCH_DELETE_FAILED("SRH-12004", "search.delete_failed", HttpStatus.SERVICE_UNAVAILABLE),

    MEDIA_INVALID_FILE("MED-12001", "media.invalid_file", HttpStatus.BAD_REQUEST),
    MEDIA_TOO_LARGE("MED-12002", "media.too_large", HttpStatus.PAYLOAD_TOO_LARGE),
    MEDIA_TYPE_NOT_ALLOWED("MED-12003", "media.type_not_allowed", HttpStatus.UNSUPPORTED_MEDIA_TYPE),
    MEDIA_NOT_FOUND("MED-12004", "media.not_found", HttpStatus.NOT_FOUND),
    MEDIA_ALREADY_DELETED("MED-12005", "media.already_deleted", HttpStatus.CONFLICT),
    MEDIA_STORAGE_UNAVAILABLE("MED-12006", "media.storage_unavailable", HttpStatus.SERVICE_UNAVAILABLE),
    MEDIA_IN_USE("MED-12007", "media.in_use", HttpStatus.CONFLICT),
    MEDIA_UPLOAD_BUSY("MED-12008", "media.upload_busy", HttpStatus.SERVICE_UNAVAILABLE);

    private final String code;
    private final String messageKey;
    private final HttpStatus httpStatus;

    ErrorCode(String code, String messageKey, HttpStatus httpStatus) {
        this.code = code;
        this.messageKey = messageKey;
        this.httpStatus = httpStatus;
    }

    public String getCode() {
        return code;
    }

    public String getMessageKey() {
        return messageKey;
    }

    public HttpStatus getHttpStatus() {
        return httpStatus;
    }
}
