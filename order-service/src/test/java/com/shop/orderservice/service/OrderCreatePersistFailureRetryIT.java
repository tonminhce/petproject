package com.shop.orderservice.service;

import com.shop.orderservice.constant.OrderStatus;
import com.shop.orderservice.dto.request.OrderCreateRequest;
import com.shop.orderservice.dto.response.OrderResponse;
import com.shop.orderservice.entity.Cart;
import com.shop.orderservice.entity.CartItem;
import com.shop.orderservice.entity.IdempotencyKey;
import com.shop.orderservice.entity.Order;
import com.shop.orderservice.support.AbstractOrderServiceIT;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

class OrderCreatePersistFailureRetryIT extends AbstractOrderServiceIT {

    private static final String INVENTORY_RELEASE = "/api/v1/inventory/reservations/.*/release";
    private static final String PROMOTION_RELEASE = "/api/v1/promotions/reservations/.*/release";

    @MockitoSpyBean
    OrderEventPublisher orderEventPublisher;

    private UUID userId;
    private UUID productId;

    @BeforeEach
    void setup() {
        userId = UUID.randomUUID();
        productId = UUID.randomUUID();
        Cart cart = cartRepository.save(Cart.builder()
            .userId(userId).subtotal(BigDecimal.ZERO).build());
        cartItemRepository.save(CartItem.builder()
            .cartId(cart.getId()).productId(productId)
            .productTitle("Test Product").unitPrice(new BigDecimal("100.00")).quantity(2).build());
    }

    @Test
    void finalPersistFailureReleasesOnceAbortsTheKeyAndSameKeyRetrySucceeds() {
        String key = "persist-failure-retry-key";
        UUID promoReservationId = UUID.randomUUID();
        productServer.stubFor(get(urlEqualTo("/api/v1/products/" + productId))
            .willReturn(okJson("""
                {"success":true,"code":"OK","data":{"id":"%s","title":"Test Product","priceUnit":100.00}}
                """.formatted(productId))));
        inventoryServer.stubFor(post(urlEqualTo("/api/v1/inventory/" + productId + "/reserve"))
            .willReturn(okJson("""
                {"success":true,"code":"OK","data":{"reservationId":"%s","productId":"%s","quantity":2}}
                """.formatted(UUID.randomUUID(), productId))));
        inventoryServer.stubFor(post(urlMatching(INVENTORY_RELEASE))
            .willReturn(aResponse().withStatus(200)));
        promotionServer.stubFor(post(urlEqualTo("/api/v1/promotions/SAVE10/reserve"))
            .willReturn(okJson("""
                {"success":true,"code":"OK","data":{"reservationId":"%s","discountAmount":20.00,"finalAmount":180.00}}
                """.formatted(promoReservationId))));
        promotionServer.stubFor(post(urlMatching(PROMOTION_RELEASE))
            .willReturn(aResponse().withStatus(200)));
        doThrow(new IllegalStateException("final persist failed"))
            .doCallRealMethod()
            .when(orderEventPublisher).publishCreated(any(Order.class), anyList());
        OrderCreateRequest request = new OrderCreateRequest(null, "SAVE10");

        assertThatThrownBy(() -> orderService.createOrder(userId, request, key))
            .hasMessageContaining("final persist failed");

        assertThat(inventoryServer.findAll(postRequestedFor(urlMatching(INVENTORY_RELEASE)))).hasSize(1);
        assertThat(promotionServer.findAll(postRequestedFor(urlMatching(PROMOTION_RELEASE)))).hasSize(1);
        assertThat(idempotencyKeyRepository.findByActorAndKey(userId.toString(), key)).isEmpty();
        assertThat(ordersOfUser()).isEmpty();
        assertThat(cartRepository.findByUserIdAndDeletedFalse(userId)).isPresent();

        OrderResponse retried = orderService.createOrder(userId, request, key);

        assertThat(retried.status()).isEqualTo(OrderStatus.PENDING);
        assertThat(ordersOfUser()).extracting(Order::getId).containsExactly(retried.id());
        assertThat(inventoryServer.findAll(postRequestedFor(urlMatching(INVENTORY_RELEASE)))).hasSize(1);
        assertThat(promotionServer.findAll(postRequestedFor(urlMatching(PROMOTION_RELEASE)))).hasSize(1);
        assertThat(idempotencyKeyRepository.findByActorAndKey(userId.toString(), key))
            .hasValueSatisfying(ik -> assertThat(ik.getResponseStatus()).isEqualTo(201));
        assertThat(cartRepository.findByUserIdAndDeletedFalse(userId)).isEmpty();
    }

    private List<Order> ordersOfUser() {
        return orderRepository.findAll().stream()
            .filter(o -> o.getUserId().equals(userId))
            .toList();
    }
}
