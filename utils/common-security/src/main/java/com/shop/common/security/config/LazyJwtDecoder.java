package com.shop.common.security.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

public final class LazyJwtDecoder implements JwtDecoder {

    private static final Logger log = LoggerFactory.getLogger(LazyJwtDecoder.class);
    private static final Duration DEFAULT_RETRY_BACKOFF = Duration.ofSeconds(5);

    private final Supplier<NimbusJwtDecoder> factory;
    private final long retryBackoffNanos;
    private final LongSupplier nanoClock;
    private final AtomicReference<JwtDecoder> delegate = new AtomicReference<>();
    private final Object buildLock = new Object();
    private boolean buildFailed;
    private long retryNotBeforeNanos;

    public LazyJwtDecoder(Supplier<NimbusJwtDecoder> factory) {
        this(factory, DEFAULT_RETRY_BACKOFF, System::nanoTime, true);
    }

    LazyJwtDecoder(Supplier<NimbusJwtDecoder> factory, Duration retryBackoff, LongSupplier nanoClock, boolean prewarm) {
        this.factory = factory;
        this.retryBackoffNanos = retryBackoff.toNanos();
        this.nanoClock = nanoClock;
        if (prewarm) {
            prewarm();
        }
    }

    @Override
    public Jwt decode(String token) throws JwtException {
        JwtDecoder live = delegate.get();
        if (live == null) {
            live = buildOrFail();
        }
        return live.decode(token);
    }

    private void prewarm() {
        Thread t = new Thread(this::buildSilently, "jwt-decoder-prewarm");
        t.setDaemon(true);
        t.start();
    }

    private void buildSilently() {
        try {
            buildOrFail();
            log.debug("JWT decoder pre-warm completed");
        } catch (JwtException e) {
            log.warn("JWT decoder pre-warm failed; requests fail fast until discovery recovers: {}", e.getMessage());
        }
    }

    private JwtDecoder buildOrFail() {
        synchronized (buildLock) {
            JwtDecoder live = delegate.get();
            if (live != null) {
                return live;
            }
            long now = nanoClock.getAsLong();
            if (buildFailed && now - retryNotBeforeNanos < 0) {
                throw new JwtException("JWT decoder unavailable; discovery retry is suspended");
            }
            try {
                live = factory.get();
            } catch (RuntimeException e) {
                buildFailed = true;
                retryNotBeforeNanos = now + retryBackoffNanos;
                throw new JwtException("Failed to build JWT decoder: " + e.getMessage(), e);
            }
            buildFailed = false;
            delegate.set(live);
            return live;
        }
    }
}
