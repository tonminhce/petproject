package com.shop.orderservice.service.impls;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.orderservice.client.ProductServiceClient;
import com.shop.orderservice.client.PromotionServiceClient;
import com.shop.orderservice.client.TaxServiceClient;
import com.shop.orderservice.dto.internal.PricingBreakdown;
import com.shop.orderservice.dto.internal.ProductSnapshot;
import com.shop.orderservice.dto.internal.PromotionReserveRequest;
import com.shop.orderservice.dto.internal.TaxCalculateRequest;
import com.shop.orderservice.dto.internal.TaxCalculateResponse;
import com.shop.orderservice.entity.CartItem;
import com.shop.orderservice.service.BoundedFanout;
import com.shop.orderservice.service.PricingService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;

@Service
@RequiredArgsConstructor
@Slf4j
public class PricingServiceImpl implements PricingService {

    private final ProductServiceClient productClient;
    private final TaxServiceClient taxClient;
    private final PromotionServiceClient promotionClient;

    private static final ExecutorService SNAPSHOT_EXECUTOR = BoundedFanout.create("pricing-snapshot-fanout");

    @Value("${order.fanout.deadline:PT10S}")
    private Duration fanoutDeadline = Duration.ofSeconds(10);

    @Override
    public PricingBreakdown calculate(UUID orderId, UUID userId, List<CartItem> items, String couponCode) {
        if (couponCode != null && !couponCode.isBlank() && !promotionClient.isEnabled()) {
            throw BusinessException.of(ErrorCode.ORDER_PROMOTION_INVALID, couponCode);
        }

        Map<String, String> mdcContext = MDC.getCopyOfContextMap();
        BoundedFanout.Batch batch = BoundedFanout.batch(SNAPSHOT_EXECUTOR,
            "pricing-snapshot-fanout", fanoutDeadline);
        Map<UUID, CompletableFuture<ProductSnapshot>> futures = new HashMap<>();
        for (CartItem item : items) {
            futures.put(item.getProductId(),
                batch.supply(() -> {
                    Map<String, String> prev = MDC.getCopyOfContextMap();
                    if (mdcContext != null) {
                        MDC.setContextMap(mdcContext);
                    }
                    try {
                        return productClient.getProduct(item.getProductId());
                    } finally {
                        if (prev != null) {
                            MDC.setContextMap(prev);
                        } else {
                            MDC.clear();
                        }
                    }
                }));
        }
        batch.await();

        Map<UUID, ProductSnapshot> snapshots = new HashMap<>();
        BigDecimal subtotal = BigDecimal.ZERO;
        for (CartItem item : items) {
            ProductSnapshot snapshot;
            try {
                snapshot = futures.get(item.getProductId()).join();
            } catch (CompletionException ce) {
                Throwable cause = ce.getCause() != null ? ce.getCause() : ce;
                if (cause instanceof RuntimeException re) throw re;
                throw new IllegalStateException("Failed to fetch product snapshot for " + item.getProductId(), cause);
            }
            snapshots.put(item.getProductId(), snapshot);
            BigDecimal lineTotal = snapshot.unitPrice().multiply(BigDecimal.valueOf(item.getQuantity()));
            subtotal = subtotal.add(lineTotal);
        }

        UUID promotionReservationId = null;
        BigDecimal discountAmount = BigDecimal.ZERO;
        if (couponCode != null && !couponCode.isBlank()) {
            var promoResp = promotionClient.reserve(
                new PromotionReserveRequest(couponCode, subtotal, userId, orderId)
            );
            promotionReservationId = promoResp.reservationId();
            discountAmount = promoResp.discountAmount();
        }

        BigDecimal taxableAmount = subtotal.subtract(discountAmount);
        var taxResp = calculateTaxSafely(taxableAmount, promotionReservationId);
        BigDecimal taxAmount = taxResp.taxAmount();

        BigDecimal total = taxableAmount.add(taxAmount);

        return new PricingBreakdown(subtotal, taxAmount, discountAmount, total, snapshots, promotionReservationId);
    }

    private TaxCalculateResponse calculateTaxSafely(BigDecimal taxableAmount, UUID promotionReservationId) {
        try {
            return taxClient.calculate(
                new TaxCalculateRequest(null, null, null, taxableAmount)
            );
        } catch (RuntimeException ex) {
            if (promotionReservationId != null) {
                try {
                    promotionClient.release(promotionReservationId);
                } catch (Exception rex) {
                    log.error("Failed to release promotion reservation {} after tax failure — TTL sweep covers",
                        promotionReservationId, rex);
                }
            }
            throw ex;
        }
    }
}
