package com.shop.common.security.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestOperations;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BaseSecurityConfigDiscoveryTimeoutTest {

    private final CountDownLatch release = new CountDownLatch(1);
    private HttpServer issuer;

    @BeforeEach
    void startSilentIssuer() throws IOException {
        issuer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer.createContext("/", exchange -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        issuer.start();
    }

    @AfterEach
    void stopSilentIssuer() {
        release.countDown();
        issuer.stop(0);
    }

    @Test
    void discoveryGivesUpWithinTheBoundedTimeoutWhenTheIssuerStaysSilent() {
        RestOperations rest = BaseSecurityConfig.discoveryRestOperations();
        String url = "http://127.0.0.1:" + issuer.getAddress().getPort() + "/.well-known/openid-configuration";

        long started = System.nanoTime();
        assertThatThrownBy(() -> rest.getForObject(url, String.class))
                .isInstanceOf(ResourceAccessException.class);
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertThat(elapsed).isLessThan(Duration.ofSeconds(10));
    }
}
