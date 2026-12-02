package com.shop.gateway.resilience;

import com.shop.gateway.filter.FilterOrder;
import com.shop.gateway.filter.GatewayErrorResponseWriter;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.bulkhead.operator.BulkheadOperator;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

public final class DownstreamResilienceFilter implements GlobalFilter, Ordered {

    static final String UNROUTED_BUCKET = "gateway-unrouted";
    static final int BULKHEAD_RETRY_AFTER_SECONDS = 1;

    private final CircuitBreakerProperties circuitBreakerProperties;
    private final BulkheadProperties bulkheadProperties;
    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final BulkheadRegistry bulkheadRegistry;
    private final GatewayErrorResponseWriter errorResponseWriter;

    public DownstreamResilienceFilter(final CircuitBreakerProperties circuitBreakerProperties,
                                      final BulkheadProperties bulkheadProperties,
                                      final CircuitBreakerRegistry circuitBreakerRegistry,
                                      final BulkheadRegistry bulkheadRegistry,
                                      final GatewayErrorResponseWriter errorResponseWriter) {
        this.circuitBreakerProperties = circuitBreakerProperties;
        this.bulkheadProperties = bulkheadProperties;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        this.bulkheadRegistry = bulkheadRegistry;
        this.errorResponseWriter = errorResponseWriter;
    }

    @Override
    public Mono<Void> filter(final ServerWebExchange exchange, final GatewayFilterChain chain) {
        final String bucket = bucketName(exchange);
        final CircuitBreaker breaker = circuitBreakerRegistry.circuitBreaker(bucket);
        final Bulkhead bulkhead = bulkheadRegistry.bulkhead(bucket);
        return Mono.defer(() -> guarded(exchange, chain, breaker, bulkhead))
                .onErrorResume(CallNotPermittedException.class,
                        ignored -> errorResponseWriter.writeServiceUnavailable(exchange, retryAfterSeconds()))
                .onErrorResume(BulkheadFullException.class,
                        ignored -> errorResponseWriter.writeRateLimited(exchange, BULKHEAD_RETRY_AFTER_SECONDS))
                .onErrorResume(DownstreamServerErrorException.class, ignored -> Mono.empty());
    }

    @Override
    public int getOrder() {
        return FilterOrder.DOWNSTREAM_RESILIENCE;
    }

    private Mono<Void> guarded(final ServerWebExchange exchange, final GatewayFilterChain chain,
                               final CircuitBreaker breaker, final Bulkhead bulkhead) {
        Mono<Void> call = Mono.defer(() -> chain.filter(exchange)).then(Mono.defer(() -> downstreamOutcome(exchange)));
        if (bulkheadProperties.enabled()) {
            call = call.transform(BulkheadOperator.of(bulkhead));
        }
        if (circuitBreakerProperties.enabled()) {
            call = call.transform(CircuitBreakerOperator.of(breaker));
        }
        return call;
    }

    private Mono<Void> downstreamOutcome(final ServerWebExchange exchange) {
        final var status = exchange.getResponse().getStatusCode();
        if (status != null && status.is5xxServerError()) {
            return Mono.error(new DownstreamServerErrorException("downstream responded with " + status));
        }
        return Mono.empty();
    }

    private String bucketName(final ServerWebExchange exchange) {
        final Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        return route == null ? UNROUTED_BUCKET : route.getId();
    }

    private int retryAfterSeconds() {
        return (int) Math.max(1, circuitBreakerProperties.waitDurationInOpenState().toSeconds());
    }
}
