package com.shop.paymentservice.client;

import com.shop.common.core.exception.BusinessException;
import com.shop.paymentservice.config.PaymentOrderLookupConfig;
import com.shop.paymentservice.config.PaymentOrderLookupProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class QaR2T05TokenTimeoutTest {

    private static HttpServer server;
    private static String base;
    private static final AtomicInteger TOKEN_CALLS = new AtomicInteger();

    @BeforeAll
    static void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/realms/ecommerce/protocol/openid-connect/token", ex -> {
            TOKEN_CALLS.incrementAndGet();
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            try {
                ex.sendResponseHeaders(500, -1);
            } finally {
                ex.close();
            }
        });
        server.start();
        base = "http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":" + server.getAddress().getPort();
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    private static OrderLookupClientHandle client(long timeoutMs) {
        PaymentOrderLookupProperties props = new PaymentOrderLookupProperties(
            base, timeoutMs, base + "/realms/ecommerce/protocol/openid-connect/token", "payment-service", "qa-secret");
        PaymentOrderLookupConfig cfg = new PaymentOrderLookupConfig();
        RestClient rc = cfg.orderLookupRestClient(RestClient.builder(), props);
        return new OrderLookupClientHandle(new OrderLookupClient(rc, cfg.paymentServiceTokenProvider(RestClient.builder(), props)));
    }

    record OrderLookupClientHandle(OrderLookupClient client) {
        Throwable call() {
            return catchThrowable(() -> client.find(UUID.randomUUID()));
        }
    }

    @Test
    void hungKeycloakTokenEndpointFailsClosedWithinThreeSecondsPerCreate() {
        TOKEN_CALLS.set(0);
        OrderLookupClientHandle h = client(3000);
        long started = System.nanoTime();
        Throwable thrown = h.call();
        long ms = (System.nanoTime() - started) / 1_000_000L;
        System.out.println("QA-R2 hung token single: elapsedMs=" + ms + " tokenCalls=" + TOKEN_CALLS.get() + " thrown=" + thrown);
        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(ms).as("lookup budget claimed for T05 is 3000ms").isLessThan(3500L);
    }

    @Test
    void fiveConcurrentCreatesDuringHungTokenAllFailClosedAndReportMaxLatency() throws Exception {
        TOKEN_CALLS.set(0);
        OrderLookupClientHandle h = client(3000);
        int n = 5;
        CyclicBarrier barrier = new CyclicBarrier(n);
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            List<Future<long[]>> fs = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                fs.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    long t = System.nanoTime();
                    Throwable thrown = h.call();
                    long ms = (System.nanoTime() - t) / 1_000_000L;
                    return new long[] {ms, thrown instanceof BusinessException ? 1 : 0};
                }));
            }
            long max = 0;
            int failClosed = 0;
            for (Future<long[]> f : fs) {
                long[] r = f.get(60, TimeUnit.SECONDS);
                max = Math.max(max, r[0]);
                failClosed += (int) r[1];
            }
            System.out.println("QA-R2 hung token concurrent x5: maxElapsedMs=" + max + " failClosed=" + failClosed
                    + " tokenCalls=" + TOKEN_CALLS.get());
            assertThat(failClosed).isEqualTo(n);
        } finally {
            pool.shutdownNow();
        }
    }
}
