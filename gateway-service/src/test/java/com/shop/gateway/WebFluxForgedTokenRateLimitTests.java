package com.shop.gateway;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.shop.gateway.support.TestKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        classes = {GatewayServiceApplication.class, WebFluxForgedTokenRateLimitTests.Props.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WebFluxForgedTokenRateLimitTests {

    private static final String SUBJECT = "11111111-1111-1111-1111-111111111111";

    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    private static final com.nimbusds.jose.jwk.RSAKey JWK = TestKeys.rsaKey();

    static final WireMockServer WIRE_MOCK = startWireMock();

    static {
        REDIS.start();
    }

    private static WireMockServer startWireMock() {
        final WireMockServer server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        server.start();
        return server;
    }

    private static final String ISSUER = WIRE_MOCK.baseUrl() + "/realms/test";

    static {
        WIRE_MOCK.stubFor(any(urlMatching("/.*")).willReturn(ok("upstream-ok")));
        WIRE_MOCK.stubFor(get(urlEqualTo("/realms/test/.well-known/openid-configuration"))
                .willReturn(okJson(TestKeys.oidcConfigurationJson(ISSUER, WIRE_MOCK.baseUrl() + TestKeys.JWKS_PATH))));
        WIRE_MOCK.stubFor(get(urlEqualTo(TestKeys.JWKS_PATH))
                .willReturn(okJson(TestKeys.jwksJson(JWK))));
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
        WIRE_MOCK.resetRequests();
        flushRedis();
    }

    @Test
    void forgedAndUnsignedBearersOnPublicRouteAreRejectedAndNeverKeyedAsUser() {
        for (int i = 0; i < 3; i++) {
            client.get().uri("/api/v1/categories")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + TestKeys.foreignKeySignedToken(ISSUER, List.of("ADMIN")))
                    .exchange()
                    .expectStatus().isUnauthorized();
            client.get().uri("/api/v1/categories")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + TestKeys.unsignedAlgNoneToken(ISSUER, List.of("ADMIN")))
                    .exchange()
                    .expectStatus().isUnauthorized();
        }

        WIRE_MOCK.verify(0, anyRequestedFor(urlMatching("/api/v1/categories.*")));
        assertThat(redisKeys()).noneMatch(key -> key.contains(SUBJECT));
    }

    @Test
    void validUserTokenOnPublicRouteIsKeyedAsUserInRedis() {
        client.get().uri("/api/v1/categories")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + TestKeys.signedToken(JWK, ISSUER, List.of("USER")))
                .exchange()
                .expectStatus().isOk();

        assertThat(redisKeys()).anyMatch(key -> key.contains(SUBJECT));
    }

    private void flushRedis() {
        var factory = redisFactory();
        try (var connection = factory.getConnection()) {
            connection.serverCommands().flushDb();
        } finally {
            factory.destroy();
        }
    }

    private List<String> redisKeys() {
        var factory = redisFactory();
        try (var connection = factory.getConnection()) {
            return connection.keyCommands().keys("*".getBytes(StandardCharsets.UTF_8)).stream()
                    .map(bytes -> new String(bytes, StandardCharsets.UTF_8))
                    .toList();
        } finally {
            factory.destroy();
        }
    }

    private LettuceConnectionFactory redisFactory() {
        var factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getFirstMappedPort()));
        factory.afterPropertiesSet();
        return factory;
    }

    @TestConfiguration
    static class Props {

        @Bean
        DynamicPropertyRegistrar forgedTokenProperties() {
            return registry -> {
                registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> ISSUER);
                registry.add("gateway.keycloak-issuer-uri", () -> ISSUER);
                registry.add("gateway.cors-allowed-origin-patterns", () -> "http://localhost:3000");
                registry.add("gateway.rate-limit.enabled", () -> "true");
                registry.add("gateway.rate-limit.global.enabled", () -> "false");
                registry.add("gateway.edge-rate-limit.enabled", () -> "true");
                registry.add("gateway.pre-auth-rate-limit.requests-per-minute", () -> "1000");
                registry.add("gateway.route-targets.overrides.product-service", WIRE_MOCK::baseUrl);
                registry.add("spring.data.redis.host", REDIS::getHost);
                registry.add("spring.data.redis.port", () -> REDIS.getFirstMappedPort());
            };
        }
    }
}
