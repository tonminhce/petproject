package com.shop.gateway.config;

import com.shop.gateway.filter.PreAuthRateLimitFilter;
import com.shop.gateway.routing.ApiPaths;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpMethod;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsWebFilter;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;

import java.util.List;

@Configuration
@EnableWebFluxSecurity
public class SecurityConfig {

    private static final String[] HTTP_METHODS = {"GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"};
    private static final List<String> EXPOSED_HEADERS = List.of(
            "Authorization",
            "Content-Type",
            "X-Request-Id",
            "X-RateLimit-Remaining",
            "X-RateLimit-Replenish-Rate",
            "X-RateLimit-Burst-Capacity",
            "X-RateLimit-Requested-Tokens");
    private static final long MAX_AGE_SECONDS = 3600L;

    private final GatewayProperties properties;

    public SecurityConfig(final GatewayProperties properties) {
        this.properties = properties;
    }

    @Bean
    public SecurityWebFilterChain securityWebFilterChain(final ServerHttpSecurity http,
                                                         final PreAuthRateLimitFilter preAuthRateLimitFilter) {
        var publicPaths = properties.publicEndpoints().toArray(String[]::new);
        var readPaths = properties.publicReadEndpoints().toArray(String[]::new);

        return http
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .cors(Customizer.withDefaults())
                .authorizeExchange(authorize -> {
                    authorize.pathMatchers(publicPaths).permitAll();
                    if (readPaths.length > 0) {
                        authorize.pathMatchers(HttpMethod.GET, readPaths).permitAll();
                        authorize.pathMatchers(HttpMethod.HEAD, readPaths).permitAll();
                    }
                    authorize.anyExchange().authenticated();
                })
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults()))
                .addFilterBefore((exchange, chain) -> preAuthRateLimitFilter.filter(exchange, chain),
                        SecurityWebFiltersOrder.AUTHENTICATION)
                .build();
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public SecurityWebFilterChain actuatorSecurityWebFilterChain(final ServerHttpSecurity http) {
        return http
                .securityMatcher(ServerWebExchangeMatchers.pathMatchers(ApiPaths.ACTUATOR_BASE + "/**"))
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .authorizeExchange(authorize -> authorize
                        .pathMatchers(HttpMethod.GET,
                                ApiPaths.ACTUATOR_HEALTH,
                                ApiPaths.ACTUATOR_HEALTH + "/**",
                                ApiPaths.ACTUATOR_INFO,
                                ApiPaths.ACTUATOR_PROMETHEUS).permitAll()
                        .anyExchange().authenticated())
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults()))
                .build();
    }

    @Bean
    public CorsWebFilter corsWebFilter() {
        var source = new UrlBasedCorsConfigurationSource();
        var config = new CorsConfiguration();
        config.setAllowedOriginPatterns(properties.corsAllowedOriginPatterns());
        config.setAllowedMethods(List.of(HTTP_METHODS));
        config.setAllowedHeaders(List.of("*"));
        config.setExposedHeaders(EXPOSED_HEADERS);
        config.setAllowCredentials(true);
        config.setMaxAge(MAX_AGE_SECONDS);
        source.registerCorsConfiguration("/**", config);
        return new CorsWebFilter(source);
    }
}
