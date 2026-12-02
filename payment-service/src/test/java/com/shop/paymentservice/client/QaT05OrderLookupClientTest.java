package com.shop.paymentservice.client;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.paymentservice.config.PaymentOrderLookupConfig;
import com.shop.paymentservice.config.PaymentOrderLookupProperties;
import com.shop.paymentservice.dto.OrderPaymentSummary;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QaT05OrderLookupClientTest {

    private static final String TOKEN = "qa-token-123";
    private static HttpServer server;
    private static String base;
    private static final AtomicReference<String> orderMode = new AtomicReference<>("ok");
    private static final AtomicReference<String> tokenMode = new AtomicReference<>("ok");
    private static final AtomicReference<String> lastAuth = new AtomicReference<>();
    private static final AtomicInteger orderCalls = new AtomicInteger();
    private static final UUID ORDER = UUID.fromString("00000000-0000-0000-0000-00000000a001");
    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-00000000a002");

    @BeforeAll
    static void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/realms/ecommerce/protocol/openid-connect/token", ex -> {
            if ("fail".equals(tokenMode.get())) { respond(ex, 500, "{\"error\":\"server_error\"}"); return; }
            respond(ex, 200, "{\"access_token\":\"" + TOKEN + "\",\"expires_in\":300,\"token_type\":\"Bearer\"}");
        });
        server.createContext("/api/v1/orders/", ex -> {
            orderCalls.incrementAndGet();
            lastAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            switch (orderMode.get()) {
                case "notfound" -> respond(ex, 404, "{\"success\":false}");
                case "forbidden" -> respond(ex, 403, "{\"success\":false}");
                case "error" -> respond(ex, 500, "{\"success\":false}");
                case "slow" -> {
                    try { Thread.sleep(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    respond(ex, 200, summaryJson());
                }
                default -> respond(ex, 200, summaryJson());
            }
        });
        server.start();
        base = "http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":" + server.getAddress().getPort();
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    private static String summaryJson() {
        return "{\"success\":true,\"data\":{\"id\":\"" + ORDER + "\",\"userId\":\"" + OWNER
            + "\",\"status\":\"PENDING\",\"total\":98.00,\"currency\":\"VND\"}}";
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
    }

    private OrderLookupClient client(long timeoutMs) {
        PaymentOrderLookupProperties props = new PaymentOrderLookupProperties(
            base, timeoutMs, base + "/realms/ecommerce/protocol/openid-connect/token", "payment-service", "qa-secret");
        PaymentOrderLookupConfig cfg = new PaymentOrderLookupConfig();
        RestClient rc = cfg.orderLookupRestClient(RestClient.builder(), props);
        return new OrderLookupClient(rc, cfg.paymentServiceTokenProvider(RestClient.builder(), props));
    }

    private void reset(String order, String token) {
        orderMode.set(order);
        tokenMode.set(token);
        lastAuth.set(null);
        orderCalls.set(0);
    }

    @Test
    void found_mapsTheSummaryAndSendsTheServiceBearerToken() {
        reset("ok", "ok");
        Optional<OrderPaymentSummary> found = client(3000).find(ORDER);

        assertThat(found).isPresent();
        assertThat(found.get().userId()).isEqualTo(OWNER);
        assertThat(found.get().status()).isEqualTo("PENDING");
        assertThat(found.get().total()).isEqualByComparingTo("98.00");
        assertThat(found.get().currency()).isEqualTo("VND");
        assertThat(lastAuth.get()).isEqualTo("Bearer " + TOKEN);
    }

    @Test
    void notFound_mapsToEmpty() {
        reset("notfound", "ok");
        assertThat(client(3000).find(ORDER)).isEmpty();
    }

    @Test
    void forbidden_failsClosedWith503NotEmpty() {
        reset("forbidden", "ok");
        assertServiceUnavailable(() -> client(3000).find(ORDER));
    }

    @Test
    void orderServiceError_failsClosedWith503() {
        reset("error", "ok");
        assertServiceUnavailable(() -> client(3000).find(ORDER));
    }

    @Test
    void tokenFailure_failsClosedWith503AndNeverCallsOrderService() {
        reset("ok", "fail");
        assertServiceUnavailable(() -> client(3000).find(ORDER));
        assertThat(orderCalls.get()).isZero();
    }

    @Test
    void slowOrderService_timesOutWithin3sBudgetAndFailsClosed() {
        reset("slow", "ok");
        long started = System.nanoTime();
        assertServiceUnavailable(() -> client(300).find(ORDER));
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        assertThat(elapsedMs).as("read timeout of 300ms must cut the 2000ms order response").isLessThan(1500L);
    }

    private static void assertServiceUnavailable(Runnable call) {
        assertThatThrownBy(call::run)
            .isInstanceOf(BusinessException.class)
            .satisfies(ex -> {
                BusinessException be = (BusinessException) ex;
                assertThat(be.getErrorCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE.getCode());
                assertThat(be.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            });
    }
}
