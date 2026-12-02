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
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserServiceImplEmailSyncTest {

    private static final String OLD_EMAIL = "alice@example.com";
    private static final String NEW_EMAIL = "alice.new@example.com";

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
                .keycloakUserId("kc-123")
                .build();
    }

    @Test
    void emailChangeIsPushedToKeycloakBeforeItIsPersisted() {
        User user = alice();
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        userService.update(userId, new UpdateUserRequest(null, NEW_EMAIL, null, null, null));

        InOrder order = inOrder(keycloakAdminClient, userRepository);
        order.verify(keycloakAdminClient).updateUserEmail("kc-123", NEW_EMAIL);
        order.verify(userRepository).save(user);
        assertThat(user.getEmail()).isEqualTo(NEW_EMAIL);
    }

    @Test
    void emailChangeIsRevertedInKeycloakWhenTheLocalWriteFailsAsDuplicate() {
        User user = alice();
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(userRepository.save(any(User.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate key uk_users_email"));

        assertThatThrownBy(() -> userService.update(userId, new UpdateUserRequest(null, NEW_EMAIL, null, null, null)))
                .isInstanceOf(BusinessException.class);

        verify(keycloakAdminClient).updateUserEmail("kc-123", NEW_EMAIL);
        verify(keycloakAdminClient).updateUserEmail("kc-123", OLD_EMAIL);
    }
}
