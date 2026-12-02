package com.shop.gateway.resilience;

import com.shop.gateway.filter.GatewayErrorResponseWriter;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

class DownstreamResilienceOperatorsTest {

    private static final String BUCKET = DownstreamResilienceFilter.UNROUTED_BUCKET;
    private static final GatewayFilterChain SUCCESS = exchange -> Mono.empty();
    private static final GatewayFilterChain NEVER = exchange -> Mono.never();

    private CircuitBreakerRegistry breakers;
    private BulkheadRegistry bulkheads;
    private DownstreamResilienceFilter filter;
    private int bulkheadSize;

    @BeforeEach
    void setUp() {
        configure(breakerProperties(), 1);
    }

    private static CircuitBreakerProperties breakerProperties() {
        return new CircuitBreakerProperties(true, 50, 4, 4, Duration.ofMillis(200), 1,
                Duration.ofSeconds(5), Duration.ofSeconds(10));
    }

    private void configure(final CircuitBreakerProperties breaker, final int maxConcurrentCalls) {
        final var bulkhead = new BulkheadProperties(true, maxConcurrentCalls);
        this.bulkheadSize = maxConcurrentCalls;
        this.breakers = CircuitBreakerRegistry.of(DownstreamResilienceConfiguration.circuitBreakerConfig(breaker));
        this.bulkheads = BulkheadRegistry.of(DownstreamResilienceConfiguration.bulkheadConfig(bulkhead));
        this.filter = new DownstreamResilienceFilter(breaker, bulkhead, breakers, bulkheads,
                new GatewayErrorResponseWriter(new ObjectMapper()));
    }

    private static MockServerWebExchange exchange() {
        return MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/products").build());
    }

    private CircuitBreaker breaker() {
        return breakers.circuitBreaker(BUCKET);
    }

    private Bulkhead bulkhead() {
        return bulkheads.bulkhead(BUCKET);
    }

    private void enterHalfOpen() {
        breaker().transitionToOpenState();
        breaker().transitionToHalfOpenState();
    }

    private void assertNoLeakedPermits() {
        assertThat(bulkhead().getMetrics().getAvailableConcurrentCalls()).isEqualTo(bulkheadSize);
        assertThat(breaker().tryAcquirePermission()).isTrue();
        breaker().releasePermission();
    }

    @Test
    void openBreakerRejectsWithoutInvokingTheDownstreamChain() {
        configure(breakerProperties(), 1);
        breaker().transitionToOpenState();
        final var invocations = new AtomicInteger();
        final GatewayFilterChain counting = exchange -> {
            invocations.incrementAndGet();
            return Mono.empty();
        };
        final var rejected = exchange();

        StepVerifier.create(filter.filter(rejected, counting)).verifyComplete();

        assertThat(rejected.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(invocations.get()).isZero();
    }

    @Test
    void successRecordsOneSuccessfulCallAndLeavesNoPermitsHeld() {
        StepVerifier.create(filter.filter(exchange(), SUCCESS)).verifyComplete();

        assertThat(breaker().getMetrics().getNumberOfSuccessfulCalls()).isEqualTo(1);
        assertThat(breaker().getMetrics().getNumberOfBufferedCalls()).isEqualTo(1);
        assertThat(breaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertNoLeakedPermits();
    }

    @Test
    void downstreamErrorPropagatesAndIsRecordedAsFailure() {
        final GatewayFilterChain failing = exchange -> Mono.error(new IllegalStateException("downstream down"));

        StepVerifier.create(filter.filter(exchange(), failing)).expectError(IllegalStateException.class).verify();

        assertThat(breaker().getMetrics().getNumberOfFailedCalls()).isEqualTo(1);
        assertNoLeakedPermits();
    }

    @Test
    void downstreamServerErrorStatusIsForwardedAndRecordedAsFailure() {
        final GatewayFilterChain badGateway = exchange -> {
            exchange.getResponse().setStatusCode(HttpStatus.BAD_GATEWAY);
            return Mono.empty();
        };
        final var downstream = exchange();

        StepVerifier.create(filter.filter(downstream, badGateway)).verifyComplete();

        assertThat(downstream.getResponse().getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(breaker().getMetrics().getNumberOfFailedCalls()).isEqualTo(1);
        assertNoLeakedPermits();
    }

    @Test
    void downstreamTimeoutPropagatesAndIsRecordedAsFailure() {
        final GatewayFilterChain slow = exchange -> Mono.<Void>never().timeout(Duration.ofMillis(20));

        StepVerifier.create(filter.filter(exchange(), slow)).expectError(TimeoutException.class).verify();

        assertThat(breaker().getMetrics().getNumberOfFailedCalls()).isEqualTo(1);
        assertNoLeakedPermits();
    }

    @Test
    void clientCancelInHalfOpenReleasesTheProbePermit() {
        enterHalfOpen();

        StepVerifier.create(filter.filter(exchange(), NEVER)).thenCancel().verify();

        final var probe = exchange();
        StepVerifier.create(filter.filter(probe, SUCCESS)).verifyComplete();
        assertThat(probe.getResponse().getStatusCode()).isNull();
        assertThat(breaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertNoLeakedPermits();
    }

    @Test
    void bulkheadRejectInHalfOpenDoesNotLeakTheProbePermit() {
        configure(breakerProperties(), 1);
        final Sinks.Empty<Void> inFlight = Sinks.empty();
        final Disposable holder = filter.filter(exchange(), exchange -> inFlight.asMono()).subscribe();
        enterHalfOpen();

        final var rejected = exchange();
        StepVerifier.create(filter.filter(rejected, SUCCESS)).verifyComplete();

        assertThat(rejected.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(breaker().tryAcquirePermission()).isTrue();
        breaker().releasePermission();

        inFlight.tryEmitEmpty();
        assertThat(holder.isDisposed()).isTrue();

        final var probe = exchange();
        StepVerifier.create(filter.filter(probe, SUCCESS)).verifyComplete();
        assertThat(probe.getResponse().getStatusCode()).isNull();
        assertThat(breaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertNoLeakedPermits();
    }

    @Test
    void twoHundredConcurrentMixedCallsLeaveNoLeakedPermits() {
        configure(new CircuitBreakerProperties(true, 100, 200, 200, Duration.ofSeconds(10), 5,
                Duration.ofSeconds(5), Duration.ofSeconds(10)), 4);

        Flux.range(0, 200)
                .flatMap(i -> Mono.defer(() -> mixedCall(i)).subscribeOn(Schedulers.parallel()), 16)
                .then()
                .block(Duration.ofSeconds(60));

        assertThat(breaker().getMetrics().getNumberOfFailedCalls()).isZero();
        assertThat(breaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertNoLeakedPermits();
    }

    private Mono<Void> mixedCall(final int i) {
        return switch (i % 3) {
            case 0 -> filter.filter(exchange(), SUCCESS);
            case 1 -> filter.filter(exchange(), NEVER)
                    .timeout(Duration.ofMillis(20))
                    .onErrorResume(TimeoutException.class, ignored -> Mono.empty());
            default -> filter.filter(exchange(), exchange -> Mono.delay(Duration.ofMillis(3)).then());
        };
    }
}
