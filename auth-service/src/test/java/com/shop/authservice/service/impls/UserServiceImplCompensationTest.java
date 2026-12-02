package com.shop.authservice.service.impls;

import com.shop.authservice.dto.request.UpdateUserRequest;
import com.shop.authservice.entity.User;
import com.shop.authservice.mapper.UserMapper;
import com.shop.authservice.repository.PasswordResetTokenRepository;
import com.shop.authservice.repository.RoleRepository;
import com.shop.authservice.repository.UserRepository;
import com.shop.authservice.service.PasswordResetEmailSender;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.keycloak.client.KeycloakAdminClient;
import com.shop.common.keycloak.client.KeycloakTokenClient;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserServiceImplCompensationTest {

    private static final String OLD_EMAIL = "alice@example.com";
    private static final String NEW_EMAIL = "alice.new@example.com";
    private static final String KEYCLOAK_ID = "kc-123";

    @Mock UserRepository userRepository;
    @Mock RoleRepository roleRepository;
    @Mock UserMapper userMapper;
    @Mock KeycloakAdminClient keycloakAdminClient;
    @Mock KeycloakTokenClient keycloakTokenClient;
    @Mock PasswordResetTokenRepository passwordResetTokenRepository;
    @Mock PasswordResetEmailSender passwordResetEmailSender;
    @Spy MeterRegistry meterRegistry = new SimpleMeterRegistry();

    @InjectMocks UserServiceImpl userService;

    private final UUID userId = UUID.randomUUID();

    private User alice() {
        return User.builder()
                .id(userId)
                .fullName("Alice Wonder")
                .username("alice")
                .email(OLD_EMAIL)
                .gender("F")
                .keycloakUserId(KEYCLOAK_ID)
                .build();
    }

    @Test
    void localFailureOtherThanADuplicateStillRevertsTheKeycloakEmail() {
        User user = alice();
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        DataAccessResourceFailureException failure = new DataAccessResourceFailureException("lock timeout");
        when(userRepository.save(any(User.class))).thenThrow(failure);

        assertThatThrownBy(() -> userService.update(userId, new UpdateUserRequest(null, NEW_EMAIL, null, null, null)))
                .isSameAs(failure);

        verify(keycloakAdminClient).updateUserEmail(KEYCLOAK_ID, NEW_EMAIL);
        verify(keycloakAdminClient).updateUserEmail(KEYCLOAK_ID, OLD_EMAIL);
    }

    @Test
    void failedEmailRevertIsCountedAsACompensationFailure() {
        User user = alice();
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(userRepository.save(any(User.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate key"));
        lenient().doThrow(new RuntimeException("keycloak unavailable"))
                .when(keycloakAdminClient).updateUserEmail(KEYCLOAK_ID, OLD_EMAIL);

        assertThatThrownBy(() -> userService.update(userId, new UpdateUserRequest(null, NEW_EMAIL, null, null, null)))
                .isInstanceOf(BusinessException.class);

        assertThat(meterRegistry.get("auth.keycloak.compensation.failures")
                .tag("compensation", "user_email_update")
                .counter()
                .count()).isEqualTo(1.0);
    }

    @Test
    void failedDeleteRevertIsCountedAsACompensationFailure() {
        when(userRepository.findById(userId)).thenReturn(Optional.of(alice()));
        when(userRepository.softDelete(userId, "admin"))
                .thenThrow(new DataAccessResourceFailureException("connection lost"));
        doThrow(new RuntimeException("keycloak unavailable"))
                .when(keycloakAdminClient).enableUser(KEYCLOAK_ID);

        assertThatThrownBy(() -> userService.delete(userId, "admin"))
                .isInstanceOf(DataAccessResourceFailureException.class);

        assertThat(meterRegistry.get("auth.keycloak.compensation.failures")
                .tag("compensation", "user_delete")
                .counter()
                .count()).isEqualTo(1.0);
    }

    @Test
    void failedResetEmailDiscardsTheIssuedTokenAndRethrows() {
        User user = alice();
        when(userRepository.findByEmail(OLD_EMAIL)).thenReturn(Optional.of(user));
        doThrow(new RuntimeException("smtp down"))
                .when(passwordResetEmailSender).sendResetEmail(anyString(), anyString(), anyString());

        assertThatThrownBy(() -> userService.forgotPassword(OLD_EMAIL))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("smtp down");

        verify(passwordResetTokenRepository, times(2)).deleteByUserId(userId);
    }
}
