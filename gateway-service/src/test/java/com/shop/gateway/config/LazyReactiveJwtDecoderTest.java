package com.shop.gateway.config;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LazyReactiveJwtDecoderTest {

    private static final Jwt JWT = Jwt.withTokenValue("token").header("alg", "none").claim("sub", "user").build();

    @Test
    void unreachableDiscoveryIsNotRetriedPerRequest() {
        AtomicInteger discoveries = new AtomicInteger();
        LazyReactiveJwtDecoder decoder = new LazyReactiveJwtDecoder(() -> {
            discoveries.incrementAndGet();
            throw new IllegalStateException("issuer unreachable");
        });

        for (int i = 0; i < 50; i++) {
            assertThatThrownBy(() -> decoder.decode("token")).isInstanceOf(JwtException.class);
        }

        assertThat(discoveries.get()).isEqualTo(1);
    }

    @Test
    void decoderRetriesDiscoveryOnlyAfterTheBackoffElapses() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        AtomicInteger discoveries = new AtomicInteger();
        ReactiveJwtDecoder live = mock(ReactiveJwtDecoder.class);
        when(live.decode("token")).thenReturn(Mono.just(JWT));
        LazyReactiveJwtDecoder decoder = new LazyReactiveJwtDecoder(() -> {
            if (discoveries.incrementAndGet() == 1) {
                throw new IllegalStateException("issuer unreachable");
            }
            return live;
        }, Duration.ofSeconds(5), clock::get);

        assertThatThrownBy(() -> decoder.decode("token")).isInstanceOf(JwtException.class);
        clock.addAndGet(Duration.ofSeconds(4).toNanos());
        assertThatThrownBy(() -> decoder.decode("token")).isInstanceOf(JwtException.class);
        assertThat(discoveries.get()).isEqualTo(1);

        clock.addAndGet(Duration.ofSeconds(2).toNanos());
        assertThat(decoder.decode("token").block()).isSameAs(JWT);
        assertThat(discoveries.get()).isEqualTo(2);
    }
}
