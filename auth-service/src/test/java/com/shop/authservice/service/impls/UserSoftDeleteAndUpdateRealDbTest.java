package com.shop.authservice.service.impls;

import com.shop.authservice.dto.request.UpdateUserRequest;
import com.shop.authservice.entity.User;
import com.shop.authservice.repository.UserRepository;
import com.shop.authservice.service.UserService;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.i18n.Messages;
import com.shop.common.keycloak.client.KeycloakAdminClient;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "shop.security.issuer-uri=http://localhost:9999/realms/test",
                "shop.jpa.auditing.enabled=false"
        })
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class UserSoftDeleteAndUpdateRealDbTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine").withStartupTimeout(Duration.ofMinutes(5))
            .withDatabaseName("auth_soft_delete")
            .withUsername("auth")
            .withPassword("auth");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.liquibase.change-log",
                () -> "classpath:db/changelog/db.changelog-master.yaml");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
    }

    @Autowired
    private UserService userService;

    @Autowired
    private UserRepository userRepository;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @MockitoBean
    private KeycloakAdminClient keycloakAdminClient;

    @Test
    void deleteSoftDeletesThroughTheProxyAndDisablesTheKeycloakAccount() {
        User user = seedUser("delete");

        assertThat(userService.delete(user.getId(), "admin")).isEqualTo("User deleted successfully");

        User stored = userRepository.findByIdIncludingDeleted(user.getId()).orElseThrow();
        assertThat(stored.isDeleted()).isTrue();
        assertThat(stored.getDeletedBy()).isEqualTo("admin");
        assertThat(stored.getDeletedAt()).isNotNull();
        verify(keycloakAdminClient).disableUser(user.getKeycloakUserId());
        verify(keycloakAdminClient, never()).enableUser(user.getKeycloakUserId());
    }

    @Test
    void restoreRevivesASoftDeletedUserThroughTheProxyAndEnablesTheKeycloakAccount() {
        User user = seedUser("restore");
        userService.delete(user.getId(), "admin");

        assertThat(userService.restore(user.getId())).isEqualTo("User restored successfully");

        User stored = userRepository.findByIdIncludingDeleted(user.getId()).orElseThrow();
        assertThat(stored.isDeleted()).isFalse();
        assertThat(stored.getDeletedBy()).isNull();
        assertThat(stored.getDeletedAt()).isNull();
        verify(keycloakAdminClient).enableUser(user.getKeycloakUserId());
    }

    @Test
    void emailConflictOnUpdateRevertsTheKeycloakEmailAndReportsEmailExists() {
        User owner = seedUser("email-owner");
        User other = seedUser("email-other");
        String originalEmail = owner.getEmail();

        assertThatThrownBy(() -> userService.update(owner.getId(),
                new UpdateUserRequest(null, other.getEmail(), null, null, null)))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getMessage()).isEqualTo(Messages.get("auth.email.exists", other.getEmail())));

        InOrder order = inOrder(keycloakAdminClient);
        order.verify(keycloakAdminClient).updateUserEmail(owner.getKeycloakUserId(), other.getEmail());
        order.verify(keycloakAdminClient).updateUserEmail(owner.getKeycloakUserId(), originalEmail);
        assertThat(userRepository.findById(owner.getId()).orElseThrow().getEmail()).isEqualTo(originalEmail);
    }

    @Test
    void phoneConflictOnUpdateRevertsTheKeycloakEmailAndReportsPhoneExists() {
        User owner = seedUser("phone-owner");
        User other = seedUser("phone-other");
        String originalEmail = owner.getEmail();
        String freshEmail = "fresh-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";

        assertThatThrownBy(() -> userService.update(owner.getId(),
                new UpdateUserRequest(null, freshEmail, null, other.getPhone(), null)))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getMessage()).isEqualTo(Messages.get("auth.phone.exists", other.getPhone())));

        InOrder order = inOrder(keycloakAdminClient);
        order.verify(keycloakAdminClient).updateUserEmail(owner.getKeycloakUserId(), freshEmail);
        order.verify(keycloakAdminClient).updateUserEmail(owner.getKeycloakUserId(), originalEmail);
        assertThat(userRepository.findById(owner.getId()).orElseThrow().getEmail()).isEqualTo(originalEmail);
    }

    private User seedUser(String label) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return userRepository.saveAndFlush(User.builder()
                .fullName("Test User " + label)
                .username(label + "-" + suffix)
                .email(label + "-" + suffix + "@example.com")
                .gender("female")
                .phone("09" + String.format("%08d", Math.abs(UUID.randomUUID().hashCode() % 100_000_000L)))
                .keycloakUserId("kc-" + UUID.randomUUID())
                .build());
    }
}
