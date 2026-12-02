package com.shop.authservice.service.impls;

import com.shop.authservice.constant.RoleName;
import com.shop.authservice.dto.request.ChangePasswordRequest;
import com.shop.authservice.dto.request.RegisterRequest;
import com.shop.authservice.dto.request.ResetPasswordRequest;
import com.shop.authservice.dto.request.UpdateUserRequest;
import com.shop.authservice.dto.response.UserResponse;
import com.shop.authservice.entity.PasswordResetToken;
import com.shop.authservice.entity.Role;
import com.shop.authservice.entity.User;
import com.shop.authservice.mapper.UserMapper;
import com.shop.authservice.repository.PasswordResetTokenRepository;
import com.shop.authservice.service.PasswordResetEmailSender;
import com.shop.authservice.repository.RoleRepository;
import com.shop.authservice.repository.UserRepository;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.common.keycloak.client.KeycloakAdminClient;
import com.shop.common.keycloak.client.KeycloakTokenClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserServiceImplTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private RoleRepository roleRepository;

    @Mock
    private UserMapper userMapper;

    @Mock
    private KeycloakAdminClient keycloakAdminClient;

    @Mock
    private KeycloakTokenClient keycloakTokenClient;

    @Mock
    private PasswordResetTokenRepository passwordResetTokenRepository;

    @Mock
    private PasswordResetEmailSender passwordResetEmailSender;

    @Spy
    private MeterRegistry meterRegistry = new SimpleMeterRegistry();

    @InjectMocks
    private UserServiceImpl userService;

    private UUID userId;
    private Role userRole;

    @BeforeEach
    void setUp() {
        userId = UUID.randomUUID();
        userRole = new Role(UUID.randomUUID(), RoleName.USER);
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private RegisterRequest registerRequest() {
        return new RegisterRequest(
                "Alice Wonder", "alice", "Passw0rd",
                "alice@example.com", "female", "0901234567",
                null, null);
    }

    private RegisterRequest registerRequestWithRoles(java.util.Set<String> roles) {
        return new RegisterRequest(
                "Alice Wonder", "alice", "Passw0rd",
                "alice@example.com", "female", "0901234567",
                null, roles);
    }

    private User newUser() {
        return User.builder()
                .id(userId)
                .fullName("Alice Wonder")
                .username("alice")
                .email("alice@example.com")
                .gender("female")
                .phone("0901234567")
                .build();
    }

    @Test
    void registerCreatesKeycloakUserAndPersistsShadowCopy() {
        RegisterRequest req = registerRequest();
        User user = newUser();
        when(userRepository.existsByUsername("alice")).thenReturn(false);
        when(userRepository.existsByEmail("alice@example.com")).thenReturn(false);
        when(userRepository.existsByPhone("0901234567")).thenReturn(false);
        when(keycloakAdminClient.createUser("alice", "alice@example.com", "Alice Wonder", "Passw0rd", List.of("USER")))
                .thenReturn("kc-123");
        when(roleRepository.findByNameIn(List.of(RoleName.USER))).thenReturn(Set.of(userRole));
        when(userMapper.toEntity(req)).thenReturn(user);
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        userService.register(req);

        assertEquals("kc-123", user.getKeycloakUserId());
        assertTrue(user.getRoles().contains(userRole));
        verify(userRepository).saveAndFlush(user);
    }

    @Test
    void registerRejectsDuplicateUsername() {
        RegisterRequest req = registerRequest();
        when(userRepository.existsByUsername("alice")).thenReturn(true);

        BusinessException ex = assertThrows(BusinessException.class, () -> userService.register(req));

        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        verify(keycloakAdminClient, never()).createUser(any(), any(), any(), any(), any());
    }

    @Test
    void registerDoesNotCreateAKeycloakUserWhenTheLocalInsertFails() {
        RegisterRequest req = registerRequest();
        when(userRepository.existsByUsername("alice")).thenReturn(false);
        when(userRepository.existsByEmail("alice@example.com")).thenReturn(false);
        when(userRepository.existsByPhone("0901234567")).thenReturn(false);
        when(roleRepository.findByNameIn(any())).thenReturn(Set.of(userRole));
        when(userMapper.toEntity(req)).thenReturn(newUser());
        when(userRepository.saveAndFlush(any(User.class))).thenThrow(new RuntimeException("db down"));

        assertThrows(RuntimeException.class, () -> userService.register(req));

        verify(keycloakAdminClient, never()).createUser(any(), any(), any(), any(), any());
    }

    @Test
    void registerRemovesTheLocalRowWhenTheKeycloakUserCannotBeCreated() {
        RegisterRequest req = registerRequest();
        when(userRepository.existsByUsername("alice")).thenReturn(false);
        when(userRepository.existsByEmail("alice@example.com")).thenReturn(false);
        when(userRepository.existsByPhone("0901234567")).thenReturn(false);
        when(roleRepository.findByNameIn(any())).thenReturn(Set.of(userRole));
        when(userMapper.toEntity(req)).thenReturn(newUser());
        when(userRepository.saveAndFlush(any(User.class))).thenReturn(newUser());
        when(keycloakAdminClient.createUser(any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("keycloak down"));

        assertThrows(RuntimeException.class, () -> userService.register(req));

        verify(userRepository).deleteById(userId);
    }

    @Test
    void registerAnswersAConcurrentDuplicateWithTheCatalogueConflict() {
        RegisterRequest req = registerRequest();
        when(userRepository.existsByUsername("alice")).thenReturn(false);
        when(userRepository.existsByEmail("alice@example.com")).thenReturn(false);
        when(userRepository.existsByPhone("0901234567")).thenReturn(false);
        when(roleRepository.findByNameIn(any())).thenReturn(Set.of(userRole));
        when(userMapper.toEntity(req)).thenReturn(newUser());
        when(userRepository.saveAndFlush(any(User.class))).thenThrow(
                new DataIntegrityViolationException("could not execute statement",
                        new java.sql.SQLException(
                                "ERROR: duplicate key value violates unique constraint \"users_username_key\"", "23505")));

        BusinessException ex = assertThrows(BusinessException.class, () -> userService.register(req));

        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertTrue(ex.getMessage().toLowerCase().contains("alice"));
        verify(keycloakAdminClient, never()).createUser(any(), any(), any(), any(), any());
    }

    @Test
    void forgotPasswordFailsWhenTheEmailCannotBeDispatched() {
        when(userRepository.findByEmail("alice@example.com")).thenReturn(Optional.of(userWithKeycloakAccount()));
        doThrow(BusinessException.of(ErrorCode.AUTH_EMAIL_SEND_FAILED))
                .when(passwordResetEmailSender).sendResetEmail(anyString(), anyString(), anyString());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> userService.forgotPassword("alice@example.com"));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatus());
    }

    @Test
    void forgotPasswordDispatchesTheTokenToTheMailbox() {
        when(userRepository.findByEmail("alice@example.com")).thenReturn(Optional.of(userWithKeycloakAccount()));
        when(passwordResetTokenRepository.save(any(PasswordResetToken.class))).thenAnswer(inv -> inv.getArgument(0));

        userService.forgotPassword("alice@example.com");

        verify(passwordResetEmailSender).sendResetEmail(eq("alice@example.com"), eq("alice"), anyString());
    }

    @Test
    void resetPasswordRejectsASecondRedemptionOfTheSameToken() {
        when(passwordResetTokenRepository.findByTokenHashAndUsedFalse(anyString()))
                .thenReturn(Optional.of(resetToken()));
        when(userRepository.findById(userId)).thenReturn(Optional.of(userWithKeycloakAccount()));
        when(passwordResetTokenRepository.consumeIfUnused(anyString())).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> userService.resetPassword(resetRequest()));

        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
        verify(keycloakAdminClient, never()).resetUserPassword(anyString(), anyString(), any(Boolean.class));
    }

    @Test
    void resetPasswordChangesThePasswordWhenTheTokenCouldBeConsumed() {
        when(passwordResetTokenRepository.findByTokenHashAndUsedFalse(anyString()))
                .thenReturn(Optional.of(resetToken()));
        when(userRepository.findById(userId)).thenReturn(Optional.of(userWithKeycloakAccount()));
        when(passwordResetTokenRepository.consumeIfUnused(anyString())).thenReturn(1);

        String message = userService.resetPassword(resetRequest());

        assertTrue(message.contains("Password reset"));
        verify(keycloakAdminClient).resetUserPassword("kc-123", "N3wPassw0rd", false);
    }

    private User userWithKeycloakAccount() {
        return User.builder()
                .id(userId)
                .fullName("Alice Wonder")
                .username("alice")
                .email("alice@example.com")
                .keycloakUserId("kc-123")
                .build();
    }

    private PasswordResetToken resetToken() {
        return PasswordResetToken.builder()
                .userId(userId)
                .tokenHash("hash")
                .expiresAt(Instant.now().plusSeconds(600))
                .used(false)
                .build();
    }

    private ResetPasswordRequest resetRequest() {
        return new ResetPasswordRequest("raw-token", "N3wPassw0rd", "N3wPassw0rd");
    }

    @Test
    void updatePersistsChangedFields() {
        User user = newUser();
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(userMapper.toResponse(user))
                .thenReturn(new UserResponse(userId, "Alice Wonder II", null, null, null, null, null));

        UpdateUserRequest req = new UpdateUserRequest("Alice Wonder II", null, null, null, null);

        UserResponse response = userService.update(userId, req);

        assertEquals("Alice Wonder II", user.getFullName());
        assertEquals("Alice Wonder II", response.fullname());
    }

    @Test
    void updateThrowsNotFoundWhenUserMissing() {
        when(userRepository.findById(userId)).thenReturn(Optional.empty());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> userService.update(userId, new UpdateUserRequest(null, null, null, null, null)));

        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
    }

    @Test
    void changePasswordRejectsMismatchedConfirmation() {
        ChangePasswordRequest req = new ChangePasswordRequest("Oldpass1", "Newpass1", "Newpass2");

        BusinessException ex = assertThrows(BusinessException.class, () -> userService.changePassword(req));

        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
    }

    @Test
    void changePasswordVerifiesOldPasswordThenResets() {
        User user = newUser();
        user.setKeycloakUserId("kc-123");
        authenticateAs(user);
        when(userRepository.findByUsername("alice")).thenReturn(Optional.of(user));
        when(keycloakTokenClient.verifyCredentials("alice", "Oldpass1")).thenReturn(true);

        ChangePasswordRequest req = new ChangePasswordRequest("Oldpass1", "Newpass1", "Newpass1");

        String result = userService.changePassword(req);

        assertEquals("Password changed successfully", result);
        verify(keycloakAdminClient).resetUserPassword("kc-123", "Newpass1", false);

        verify(keycloakAdminClient).logoutUser("kc-123");
    }

    @Test
    void changePasswordSucceedsEvenWhenSessionRevocationFails() {
        User user = newUser();
        user.setKeycloakUserId("kc-123");
        authenticateAs(user);
        when(userRepository.findByUsername("alice")).thenReturn(Optional.of(user));
        when(keycloakTokenClient.verifyCredentials("alice", "Oldpass1")).thenReturn(true);
        doThrow(new com.shop.common.keycloak.exception.KeycloakClientException(
                "revocation down", HttpStatus.SERVICE_UNAVAILABLE))
                .when(keycloakAdminClient).logoutUser("kc-123");

        ChangePasswordRequest req = new ChangePasswordRequest("Oldpass1", "Newpass1", "Newpass1");

        assertEquals("Password changed successfully", userService.changePassword(req));
        verify(keycloakAdminClient).resetUserPassword("kc-123", "Newpass1", false);
    }

    @Test
    void changePasswordRejectsWrongOldPassword() {
        User user = newUser();
        authenticateAs(user);
        when(userRepository.findByUsername("alice")).thenReturn(Optional.of(user));
        when(keycloakTokenClient.verifyCredentials("alice", "Wrong1")).thenReturn(false);

        ChangePasswordRequest req = new ChangePasswordRequest("Wrong1", "Newpass1", "Newpass1");

        BusinessException ex = assertThrows(BusinessException.class, () -> userService.changePassword(req));

        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
    }

    @Test
    void deleteSoftDeletesWhenFound() {
        User user = newUser();
        user.setKeycloakUserId("kc-123");
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(userRepository.softDelete(userId, "alice")).thenReturn(1);

        assertEquals("User deleted successfully", userService.delete(userId, "alice"));
        verify(keycloakAdminClient).disableUser("kc-123");
    }

    @Test
    void deleteThrowsNotFoundWhenMissing() {

        BusinessException ex = assertThrows(BusinessException.class, () -> userService.delete(userId, "alice"));

        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
    }

    @Test
    void restoreRevivesWhenFound() {
        User user = newUser();
        user.setKeycloakUserId("kc-123");
        when(userRepository.findByIdIncludingDeleted(userId)).thenReturn(Optional.of(user));
        when(userRepository.restore(userId)).thenReturn(1);

        assertEquals("User restored successfully", userService.restore(userId));
        verify(keycloakAdminClient).enableUser("kc-123");
    }

    @Test
    void deleteRestoresKeycloakAccountWhenTheLocalSoftDeleteAffectsNothing() {
        User user = newUser();
        user.setKeycloakUserId("kc-123");
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(userRepository.softDelete(userId, "alice")).thenReturn(0);

        assertThrows(BusinessException.class, () -> userService.delete(userId, "alice"));
        verify(keycloakAdminClient).disableUser("kc-123");
        verify(keycloakAdminClient).enableUser("kc-123");
    }

    @Test
    void deleteRestoresKeycloakAccountWhenTheLocalSoftDeleteFails() {
        User user = newUser();
        user.setKeycloakUserId("kc-123");
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(userRepository.softDelete(userId, "alice"))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException("boom"));

        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                () -> userService.delete(userId, "alice"));
        verify(keycloakAdminClient).enableUser("kc-123");
    }

    @Test
    void restoreDisablesKeycloakAccountAgainWhenTheLocalRestoreAffectsNothing() {
        User user = newUser();
        user.setKeycloakUserId("kc-123");
        when(userRepository.findByIdIncludingDeleted(userId)).thenReturn(Optional.of(user));
        when(userRepository.restore(userId)).thenReturn(0);

        assertThrows(BusinessException.class, () -> userService.restore(userId));
        verify(keycloakAdminClient).enableUser("kc-123");
        verify(keycloakAdminClient).disableUser("kc-123");
    }

    @Test
    void identityProviderCallsAreNotMadeInsideADatabaseTransaction() throws NoSuchMethodException {
        assertThat(UserServiceImpl.class.getMethod("delete", UUID.class, String.class)
                .isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class)).isFalse();
        assertThat(UserServiceImpl.class.getMethod("restore", UUID.class)
                .isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class)).isFalse();
        assertThat(UserServiceImpl.class.getMethod("resetPassword", com.shop.authservice.dto.request.ResetPasswordRequest.class)
                .isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class)).isFalse();
    }

    @Test
    void forgotPasswordMailIsNotSentInsideADatabaseTransaction() throws NoSuchMethodException {
        assertThat(UserServiceImpl.class.getMethod("forgotPassword", String.class)
                .isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class)).isFalse();
    }

    @Test
    void findByUsernameReturnsUser() {
        User user = newUser();
        when(userRepository.findByUsername("alice")).thenReturn(Optional.of(user));
        when(userMapper.toResponse(user))
                .thenReturn(new UserResponse(userId, null, "alice", null, null, null, null));

        assertEquals("alice", userService.findByUsername("alice").username());
    }

    @Test
    void findByIdReturnsUser() {
        User user = newUser();
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(userMapper.toResponse(user))
                .thenReturn(new UserResponse(userId, null, "alice", null, null, null, null));

        assertEquals("alice", userService.findById(userId).username());
    }

    @Test
    void findByUsernameThrowsNotFoundWhenMissing() {
        when(userRepository.findByUsername("nobody")).thenReturn(Optional.empty());

        BusinessException ex = assertThrows(BusinessException.class, () -> userService.findByUsername("nobody"));

        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
    }

    @Test
    void findAllUsersMapsToPage() {
        when(userRepository.findAll(any(PageRequest.class))).thenReturn(new PageImpl<>(List.of(newUser())));
        when(userMapper.toResponse(any(User.class)))
                .thenReturn(new UserResponse(userId, null, "alice", null, null, null, null));

        Page<UserResponse> page = userService.findAllUsers(0, 10, "id", "ASC");

        assertEquals(1, page.getTotalElements());
        assertEquals("alice", page.getContent().get(0).username());
    }



    @Test
    void registerStripsDisallowedRolesFromRequest() {
        RegisterRequest req = registerRequestWithRoles(Set.of("ADMIN", "USER", "SERVICE"));
        when(userRepository.existsByUsername("alice")).thenReturn(false);
        when(userRepository.existsByEmail("alice@example.com")).thenReturn(false);
        when(userRepository.existsByPhone("0901234567")).thenReturn(false);
        when(keycloakAdminClient.createUser("alice", "alice@example.com", "Alice Wonder",
                "Passw0rd", List.of("USER")))
                .thenReturn("kc-123");
        when(roleRepository.findByNameIn(List.of(RoleName.USER))).thenReturn(Set.of(userRole));
        when(userMapper.toEntity(req)).thenReturn(newUser());
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        userService.register(req);

        verify(keycloakAdminClient).createUser("alice", "alice@example.com",
                "Alice Wonder", "Passw0rd", List.of("USER"));
        verify(roleRepository).findByNameIn(List.of(RoleName.USER));
    }

    @Test
    void registerEmptyRolesDefaultsToUser() {
        RegisterRequest req = registerRequest();
        when(userRepository.existsByUsername("alice")).thenReturn(false);
        when(userRepository.existsByEmail("alice@example.com")).thenReturn(false);
        when(userRepository.existsByPhone("0901234567")).thenReturn(false);
        when(keycloakAdminClient.createUser("alice", "alice@example.com", "Alice Wonder",
                "Passw0rd", List.of("USER")))
                .thenReturn("kc-123");
        when(roleRepository.findByNameIn(List.of(RoleName.USER))).thenReturn(Set.of(userRole));
        when(userMapper.toEntity(req)).thenReturn(newUser());
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        userService.register(req);

        verify(keycloakAdminClient).createUser("alice", "alice@example.com",
                "Alice Wonder", "Passw0rd", List.of("USER"));
    }

    @Test
    void registerAllDisallowedRolesFallsBackToUser() {
        RegisterRequest req = registerRequestWithRoles(Set.of("ADMIN", "SERVICE", "MANAGER"));
        when(userRepository.existsByUsername("alice")).thenReturn(false);
        when(userRepository.existsByEmail("alice@example.com")).thenReturn(false);
        when(userRepository.existsByPhone("0901234567")).thenReturn(false);
        when(keycloakAdminClient.createUser("alice", "alice@example.com", "Alice Wonder",
                "Passw0rd", List.of("USER")))
                .thenReturn("kc-123");
        when(roleRepository.findByNameIn(List.of(RoleName.USER))).thenReturn(Set.of(userRole));
        when(userMapper.toEntity(req)).thenReturn(newUser());
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        userService.register(req);

        verify(keycloakAdminClient).createUser("alice", "alice@example.com",
                "Alice Wonder", "Passw0rd", List.of("USER"));
        verify(roleRepository).findByNameIn(List.of(RoleName.USER));
        verify(keycloakAdminClient, never()).createUser(anyString(), anyString(), anyString(),
                anyString(), eq(List.of()));
    }


    @Test
    void findAllUsersClampsSizeAt100() {
        when(userRepository.findAll(any(PageRequest.class))).thenReturn(new PageImpl<>(List.of()));

        userService.findAllUsers(0, 99_999, "id", "ASC");

        org.mockito.ArgumentCaptor<PageRequest> captor =
                org.mockito.ArgumentCaptor.forClass(PageRequest.class);
        verify(userRepository).findAll(captor.capture());
        PageRequest sent = captor.getValue();
        assertEquals(100, sent.getPageSize());
        assertEquals(0, sent.getPageNumber());
    }

    @Test
    void findAllUsersNegativePageAndZeroSizeDefaultsToSafe() {
        when(userRepository.findAll(any(PageRequest.class))).thenReturn(new PageImpl<>(List.of()));

        userService.findAllUsers(-5, 0, "id", "ASC");

        org.mockito.ArgumentCaptor<PageRequest> captor =
                org.mockito.ArgumentCaptor.forClass(PageRequest.class);
        verify(userRepository).findAll(captor.capture());
        PageRequest sent = captor.getValue();
        assertEquals(0, sent.getPageNumber());
        assertEquals(1, sent.getPageSize());
    }

    private void authenticateAs(User user) {
        Jwt jwt = new Jwt(
                "token-value",
                Instant.now(),
                Instant.now().plusSeconds(300),
                Map.of("alg", "RS256", "typ", "JWT"),
                Map.of("sub", user.getId().toString(), "preferred_username", user.getUsername())
        );
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, List.of())
        );
    }
}
