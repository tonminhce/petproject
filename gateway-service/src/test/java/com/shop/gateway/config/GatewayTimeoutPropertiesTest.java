package com.shop.gateway.config;

import com.shop.gateway.resilience.CircuitBreakerProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayTimeoutPropertiesTest {

    private static Binder applicationYamlBinder() throws IOException {
        final var environment = new StandardEnvironment();
        new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"))
                .forEach(environment.getPropertySources()::addLast);
        return Binder.get(environment);
    }

    @Test
    void httpClientTimeoutsBindFromTheGatewayConfiguration() throws IOException {
        final HttpClientProperties httpClient = applicationYamlBinder()
                .bind("spring.cloud.gateway.server.webflux.httpclient", HttpClientProperties.class)
                .get();

        assertThat(httpClient.getConnectTimeout()).isEqualTo(2000);
        assertThat(httpClient.getResponseTimeout()).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void redisCommandTimeoutBindsFromTheGatewayConfiguration() throws IOException {
        final Duration timeout = applicationYamlBinder().bind("spring.data.redis.timeout", Duration.class).get();

        assertThat(timeout).isEqualTo(Duration.ofMillis(500));
    }

    @Test
    void halfOpenMaxWaitBindsFromTheGatewayConfiguration() throws IOException {
        final CircuitBreakerProperties breaker = applicationYamlBinder()
                .bind("gateway.resilience.circuit-breaker", CircuitBreakerProperties.class)
                .get();

        assertThat(breaker.maxWaitDurationInHalfOpenState()).isEqualTo(Duration.ofSeconds(10));
    }
}
