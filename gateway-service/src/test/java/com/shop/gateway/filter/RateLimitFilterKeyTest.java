package com.shop.gateway.filter;

import com.shop.gateway.ratelimit.EdgeRateLimitDecision;
import com.shop.gateway.ratelimit.EdgeRateLimiter;
import com.shop.gateway.ratelimit.RateLimitOutageGuard;
import com.shop.gateway.ratelimit.RedisOutagePolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebExchangeDecorator;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.security.Principal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RateLimitFilterKeyTest {

    private static final String BACKOFFICE_PATH = "/api/v1/backoffice/products";

    private EdgeRateLimiter rateLimiter;
    private GatewayFilterChain chain;
    private GatewayErrorResponseWriter errorWriter;
    private RateLimitOutageGuard outageGuard;

    @BeforeEach
    void setUp() {
        rateLimiter = mock(EdgeRateLimiter.class);
        chain = mock(GatewayFilterChain.class);
        errorWriter = new GatewayErrorResponseWriter(new ObjectMapper());
        outageGuard = new RateLimitOutageGuard(RedisOutagePolicy.FAIL_CLOSED, errorWriter);
        when(chain.filter(any())).thenReturn(Mono.empty());
        when(rateLimiter.acquire(any(), any(), anyInt())).thenReturn(Mono.just(EdgeRateLimitDecision.allowed(9)));
    }

    private RateLimitFilter filter(final ClientIpResolver ipResolver) {
        return new RateLimitFilter(new EdgeRateLimitProperties(true, 10, 60), errorWriter, ipResolver,
                rateLimiter, outageGuard);
    }

    private static ClientIpResolver peerOnlyResolver() {
        return new ClientIpResolver(new TrustedProxyPolicy(List.of(), 0));
    }

    private static MockServerWebExchange anonymousExchange(final String peer) {
        var request = MockServerHttpRequest.get("http://gateway.local" + BACKOFFICE_PATH);
        if (peer != null) {
            request.remoteAddress(new InetSocketAddress(peer, 101));
        }
        return MockServerWebExchange.from(request.build());
    }

    private static ServerWebExchange authenticatedExchange(final String peer, final String subject) {
        var exchange = anonymousExchange(peer);
        Principal principal = new TestingAuthenticationToken(subject, "credentials", List.of());
        return new ServerWebExchangeDecorator(exchange) {
            @Override
            public Mono<Principal> getPrincipal() {
                return Mono.just(principal);
            }
        };
    }

    @Test
    void anonymousRequestIsMeteredByTheResolvedPeerAddress() {
        var filter = filter(peerOnlyResolver());

        filter.filter(anonymousExchange("203.0.113.7"), chain).block();

        verify(rateLimiter).acquire(eq("BACKOFFICE"), eq("203.0.113.7"), eq(10));
    }

    @Test
    void authenticatedRequestIsMeteredBySubjectNotByAddress() {
        var filter = filter(peerOnlyResolver());

        filter.filter(authenticatedExchange("203.0.113.7", "user-42"), chain).block();

        verify(rateLimiter).acquire(eq("BACKOFFICE"), eq("user:user-42"), eq(10));
    }

    @Test
    void twoAuthenticatedUsersBehindOneAddressGetDistinctKeys() {
        var filter = filter(peerOnlyResolver());

        filter.filter(authenticatedExchange("203.0.113.7", "user-1"), chain).block();
        filter.filter(authenticatedExchange("203.0.113.7", "user-2"), chain).block();

        verify(rateLimiter).acquire(eq("BACKOFFICE"), eq("user:user-1"), eq(10));
        verify(rateLimiter).acquire(eq("BACKOFFICE"), eq("user:user-2"), eq(10));
    }

    @Test
    void anonymousRequestBehindTrustedProxyIsMeteredByForwardedClient() {
        var trustedResolver = new ClientIpResolver(new TrustedProxyPolicy(List.of("10.0.0.0/8"), 1));
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("http://gateway.local" + BACKOFFICE_PATH)
                .remoteAddress(new InetSocketAddress("10.0.0.1", 101))
                .header("X-Forwarded-For", "203.0.113.7")
                .build());
        var filter = filter(trustedResolver);

        filter.filter(exchange, chain).block();

        verify(rateLimiter).acquire(eq("BACKOFFICE"), eq("203.0.113.7"), eq(10));
    }

    @Test
    void requestWithoutResolvableAddressIsMeteredInTheSharedUnknownBucket() {
        var filter = filter(peerOnlyResolver());

        filter.filter(anonymousExchange(null), chain).block();

        verify(rateLimiter).acquire(eq("BACKOFFICE"), eq(ClientIpResolver.UNKNOWN_IP), eq(10));
    }
}
