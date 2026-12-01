package com.shop.common.spring.security;

import com.shop.common.security.config.BaseSecurityConfig;
import com.shop.common.security.config.SecurityProperties;
import com.shop.common.spring.CommonLibraryStarter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.TestPropertySource;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        classes = CommonLibraryStarter.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE
)
@TestPropertySource(properties = {
        "spring.application.name=payment-service",
        "shop.security.issuer-uri=http://keycloak:8080/realms/ecommerce",
        "shop.storage.enabled=false",
        "shop.kafka.enabled=false",
        "shop.jpa.auditing.enabled=false",
        "shop.keycloak.server-url=http://localhost:9999",
        "shop.keycloak.realm=test",
        "shop.keycloak.client-id=test",
        "shop.keycloak.admin-username=admin",
        "shop.keycloak.admin-password=admin",
        "spring.autoconfigure.exclude="
                + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
                + "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration,"
                + "org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration"
})
class AudienceBootRegistrationTest {

    private static final String ISSUER = "http://keycloak:8080/realms/ecommerce";
    private static final String IMPORTS_FILE =
            "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports";
    private static final String AUDIENCE_AUTOCONFIGURATION =
            "com.shop.common.spring.autoconfigure.AudienceAutoConfiguration";

    @Autowired
    private Environment environment;

    @Test
    @DisplayName("the audience auto-configuration is registered next to the common-spring auto-configurations")
    void theAudienceAutoConfigurationIsRegisteredForBootDiscovery() throws Exception {
        List<String> commonSpringImports = null;
        for (URL url : Collections.list(getClass().getClassLoader().getResources(IMPORTS_FILE))) {
            String content;
            try (InputStream in = url.openStream()) {
                content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (content.contains("com.shop.common.spring.autoconfigure.I18nAutoConfiguration")) {
                commonSpringImports = content.lines().map(String::trim).toList();
            }
        }
        assertThat(commonSpringImports).as("common-spring AutoConfiguration.imports must be on the classpath").isNotNull();
        assertThat(commonSpringImports).contains(AUDIENCE_AUTOCONFIGURATION);
    }

    @Test
    @DisplayName("the per-service client allowlist is published for the payment-service audience")
    void thePerServiceAllowlistIsPublishedToTheEnvironment() {
        assertThat(environment.getProperty("shop.security.expected-client-ids"))
                .isEqualTo("ecommerce-client,order-service");
    }

    @Test
    @DisplayName("a service token from a client in the per-service allowlist is accepted")
    void aServiceTokenFromAnAllowedServiceClientIsAccepted() throws Exception {
        OAuth2TokenValidator<Jwt> validator = validatorChain();

        assertThat(validator.validate(token(ISSUER, "order-service", false)).hasErrors()).isFalse();
    }

    @Test
    @DisplayName("a user token from the ecommerce client is accepted")
    void aUserTokenFromTheEcommerceClientIsAccepted() throws Exception {
        OAuth2TokenValidator<Jwt> validator = validatorChain();

        assertThat(validator.validate(token(ISSUER, "ecommerce-client", false)).hasErrors()).isFalse();
    }

    @Test
    @DisplayName("a token from an unknown client is rejected")
    void aTokenFromAnUnknownClientIsRejected() throws Exception {
        OAuth2TokenValidator<Jwt> validator = validatorChain();

        assertThat(validator.validate(token(ISSUER, "unknown-client", false)).hasErrors()).isTrue();
    }

    @Test
    @DisplayName("a token from a real service client that does not call payment-service is rejected")
    void aTokenFromAServiceClientOutsideTheAllowlistIsRejected() throws Exception {
        OAuth2TokenValidator<Jwt> validator = validatorChain();

        assertThat(validator.validate(token(ISSUER, "media-service", false)).hasErrors()).isTrue();
    }

    @Test
    @DisplayName("an allowed client token from an unexpected issuer is still rejected")
    void anAllowedClientTokenFromAnUnexpectedIssuerIsRejected() throws Exception {
        OAuth2TokenValidator<Jwt> validator = validatorChain();

        assertThat(validator.validate(token("http://evil:8080/realms/ecommerce", "order-service", false)).hasErrors())
                .isTrue();
    }

    @Test
    @DisplayName("an allowed client token that has expired is still rejected")
    void anExpiredAllowedClientTokenIsRejected() throws Exception {
        OAuth2TokenValidator<Jwt> validator = validatorChain();

        assertThat(validator.validate(token(ISSUER, "order-service", true)).hasErrors()).isTrue();
    }

    private OAuth2TokenValidator<Jwt> validatorChain() throws Exception {
        SecurityProperties properties = Binder.get(environment)
                .bind("shop.security", SecurityProperties.class)
                .get();
        Method method = BaseSecurityConfig.class.getDeclaredMethod("buildValidatorChain");
        method.setAccessible(true);
        return (OAuth2TokenValidator<Jwt>) method.invoke(new BaseSecurityConfig(properties));
    }

    private static Jwt token(String issuer, String azp, boolean expired) {
        Instant now = Instant.now();
        Instant issuedAt = expired ? now.minus(10, ChronoUnit.MINUTES) : now;
        Instant expiresAt = expired ? now.minus(5, ChronoUnit.MINUTES) : now.plus(5, ChronoUnit.MINUTES);
        return Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .claim("iss", issuer)
                .claim("azp", azp)
                .issuedAt(issuedAt)
                .expiresAt(expiresAt)
                .build();
    }
}
