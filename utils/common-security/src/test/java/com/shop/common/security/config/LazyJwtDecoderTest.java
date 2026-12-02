package com.shop.common.security.config;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LazyJwtDecoderTest {

    private static final Jwt JWT = Jwt.withTokenValue("token").header("alg", "none").claim("sub", "user").build();

    @Test
    void unreachableDiscoveryIsNotRetriedPerRequest() throws InterruptedException {
        AtomicInteger discoveries = new AtomicInteger();
        LazyJwtDecoder decoder = new LazyJwtDecoder(() -> {
            discoveries.incrementAndGet();
            throw new IllegalStateException("issuer unreachable");
        });
        awaitAtLeastOne(discoveries);

        for (int i = 0; i < 50; i++) {
            assertThatThrownBy(() -> decoder.decode("token")).isInstanceOf(JwtException.class);
        }

        assertThat(discoveries.get()).isEqualTo(1);
    }

    @Test
    void concurrentFirstDecodesShareOneDiscoveryAttempt() throws Exception {
        AtomicInteger discoveries = new AtomicInteger();
        NimbusJwtDecoder nimbus = mock(NimbusJwtDecoder.class);
        when(nimbus.decode("token")).thenReturn(JWT);
        LazyJwtDecoder decoder = new LazyJwtDecoder(() -> {
            discoveries.incrementAndGet();
            sleepQuietly(100);
            return nimbus;
        }, Duration.ofSeconds(5), System::nanoTime, false);

        int callers = 16;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Jwt>> results = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return decoder.decode("token");
                }));
            }
            start.countDown();
            for (Future<Jwt> result : results) {
                assertThat(result.get(10, TimeUnit.SECONDS)).isSameAs(JWT);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(discoveries.get()).isEqualTo(1);
    }

    @Test
    void decoderRetriesDiscoveryOnlyAfterTheBackoffElapses() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        AtomicInteger discoveries = new AtomicInteger();
        NimbusJwtDecoder nimbus = mock(NimbusJwtDecoder.class);
        when(nimbus.decode("token")).thenReturn(JWT);
        LazyJwtDecoder decoder = new LazyJwtDecoder(() -> {
            if (discoveries.incrementAndGet() == 1) {
                throw new IllegalStateException("issuer unreachable");
            }
            return nimbus;
        }, Duration.ofSeconds(5), clock::get, false);

        assertThatThrownBy(() -> decoder.decode("token")).isInstanceOf(JwtException.class);
        clock.addAndGet(Duration.ofSeconds(4).toNanos());
        assertThatThrownBy(() -> decoder.decode("token")).isInstanceOf(JwtException.class);
        assertThat(discoveries.get()).isEqualTo(1);

        clock.addAndGet(Duration.ofSeconds(2).toNanos());
        assertThat(decoder.decode("token")).isSameAs(JWT);
        assertThat(discoveries.get()).isEqualTo(2);
    }

    private static void awaitAtLeastOne(AtomicInteger counter) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (counter.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(counter.get()).isGreaterThanOrEqualTo(1);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
