package com.shop.gateway;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.time.Duration;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        classes = {GatewayServiceApplication.class, WebFluxDownstreamTimeoutTests.TimeoutProps.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WebFluxDownstreamTimeoutTests {

    static final WireMockServer WIRE_MOCK = startWireMock();

    private static WireMockServer startWireMock() {
        final WireMockServer server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        server.start();
        return server;
    }

    static {
        WIRE_MOCK.stubFor(get(urlEqualTo("/api/v1/categories/slow"))
                .willReturn(ok("slow").withFixedDelay(3000)));
        WIRE_MOCK.stubFor(get(urlEqualTo("/api/v1/categories/fast"))
                .willReturn(ok("fast")));
    }

    @LocalServerPort
    int port;

    WebTestClient client;

    @BeforeEach
    void setUp() {
        client = WebTestClient.bindToServer()
                .baseUrl("http://localhost:" + port)
                .responseTimeout(Duration.ofSeconds(10))
                .build();
    }

    @Test
    void slowDownstreamIsCutByResponseTimeoutAndNextCallStillSucceeds() {
        long started = System.nanoTime();
        client.get().uri("/api/v1/categories/slow")
                .exchange()
                .expectStatus().isEqualTo(504);
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
        assertThat(elapsed).isLessThan(Duration.ofSeconds(2));

        client.get().uri("/api/v1/categories/fast")
                .exchange()
                .expectStatus().isOk();
    }

    @TestConfiguration
    static class TimeoutProps {

        @Bean
        DynamicPropertyRegistrar timeoutProperties() {
            return registry -> {
                registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> "http://localhost:9999/realms/test");
                registry.add("gateway.keycloak-issuer-uri", () -> "http://localhost:9999/realms/test");
                registry.add("gateway.cors-allowed-origin-patterns", () -> "http://localhost:3000");
                registry.add("gateway.rate-limit.enabled", () -> "false");
                registry.add("gateway.edge-rate-limit.enabled", () -> "false");
                registry.add("gateway.rate-limit.global.enabled", () -> "false");
                registry.add("spring.cloud.gateway.server.webflux.httpclient.response-timeout", () -> "300ms");
                registry.add("gateway.resilience.bulkhead.max-concurrent-calls", () -> "1");
                registry.add("gateway.route-targets.overrides.product-service", WIRE_MOCK::baseUrl);
            };
        }
    }
}
