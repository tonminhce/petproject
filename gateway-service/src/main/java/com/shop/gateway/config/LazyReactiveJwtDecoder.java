package com.shop.gateway.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

public final class LazyReactiveJwtDecoder implements ReactiveJwtDecoder {

    private static final Logger log = LoggerFactory.getLogger(LazyReactiveJwtDecoder.class);
    private static final Duration DEFAULT_RETRY_BACKOFF = Duration.ofSeconds(5);

    private final Supplier<ReactiveJwtDecoder> factory;
    private final long retryBackoffNanos;
    private final LongSupplier nanoClock;
    private final AtomicReference<ReactiveJwtDecoder> delegate = new AtomicReference<>();
    private final Object buildLock = new Object();
    private boolean buildFailed;
    private long retryNotBeforeNanos;

    public LazyReactiveJwtDecoder(Supplier<ReactiveJwtDecoder> factory) {
        this(factory, DEFAULT_RETRY_BACKOFF, System::nanoTime);
    }

    LazyReactiveJwtDecoder(Supplier<ReactiveJwtDecoder> factory, Duration retryBackoff, LongSupplier nanoClock) {
        this.factory = factory;
        this.retryBackoffNanos = retryBackoff.toNanos();
        this.nanoClock = nanoClock;
    }

    @Override
    public Mono<Jwt> decode(String token) throws JwtException {
        ReactiveJwtDecoder live = delegate.get();
        if (live == null) {
            live = buildOrFail();
        }
        return live.decode(token);
    }

    private ReactiveJwtDecoder buildOrFail() {
        synchronized (buildLock) {
            ReactiveJwtDecoder live = delegate.get();
            if (live != null) {
                return live;
            }
            long now = nanoClock.getAsLong();
            if (buildFailed && now - retryNotBeforeNanos < 0) {
                throw new JwtException("Gateway JWT decoder unavailable; discovery retry is suspended");
            }
            try {
                live = factory.get();
            } catch (RuntimeException e) {
                buildFailed = true;
                retryNotBeforeNanos = now + retryBackoffNanos;
                throw new JwtException("Failed to build the gateway JWT decoder: " + e.getMessage(), e);
            }
            buildFailed = false;
            delegate.set(live);
            log.info("Gateway JWT decoder built");
            return live;
        }
    }
}
