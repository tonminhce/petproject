package com.shop.inventoryservice.security;

import com.shop.common.security.config.BaseSecurityConfig;
import com.shop.common.security.config.SecurityProperties;
import com.shop.inventoryboot.AudienceBootProbe;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.TestPropertySource;

import java.lang.reflect.Method;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        classes = AudienceBootProbe.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE
)
@TestPropertySource(properties = {
        "spring.application.name=inventory-service",
        "shop.security.issuer-uri=http://keycloak:8080/realms/ecommerce",
        "shop.kafka.enabled=false",
        "shop.jpa.auditing.enabled=false",
        "spring.liquibase.enabled=false",
        "spring.cache.type=none",
        "spring.autoconfigure.exclude="
                + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
                + "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration,"
                + "org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration"
})
class AudienceBootIntegrationTest {

    private static final String ISSUER = "http://keycloak:8080/realms/ecommerce";

    @Autowired
    private Environment environment;

    @Test
    void theInventoryAllowlistIsResolvedFromTheSharedPerServiceMapping() {
        assertThat(environment.getProperty("shop.security.expected-client-ids"))
                .isEqualTo("ecommerce-client,order-service,product-service");
    }

    @Test
    void orderServiceTokenIsAcceptedByInventory() throws Exception {
        assertThat(validatorChain().validate(token("order-service")).hasErrors()).isFalse();
    }

    @Test
    void productServiceTokenIsAcceptedByInventory() throws Exception {
        assertThat(validatorChain().validate(token("product-service")).hasErrors()).isFalse();
    }

    @Test
    void userTokenFromEcommerceClientIsAcceptedByInventory() throws Exception {
        assertThat(validatorChain().validate(token("ecommerce-client")).hasErrors()).isFalse();
    }

    @Test
    void tokenFromUnknownClientIsRejectedByInventory() throws Exception {
        assertThat(validatorChain().validate(token("unknown-client")).hasErrors()).isTrue();
    }

    @Test
    void tokenFromServiceThatDoesNotCallInventoryIsRejected() throws Exception {
        assertThat(validatorChain().validate(token("rating-service")).hasErrors()).isTrue();
    }

    private OAuth2TokenValidator<Jwt> validatorChain() throws Exception {
        SecurityProperties properties = Binder.get(environment)
                .bind("shop.security", SecurityProperties.class)
                .get();
        Method method = BaseSecurityConfig.class.getDeclaredMethod("buildValidatorChain");
        method.setAccessible(true);
        return (OAuth2TokenValidator<Jwt>) method.invoke(new BaseSecurityConfig(properties));
    }

    private static Jwt token(String azp) {
        Instant now = Instant.now();
        return Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .claim("iss", ISSUER)
                .claim("azp", azp)
                .issuedAt(now)
                .expiresAt(now.plus(5, ChronoUnit.MINUTES))
                .build();
    }
}
