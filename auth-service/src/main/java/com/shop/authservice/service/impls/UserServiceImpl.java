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
import com.shop.authservice.repository.RoleRepository;
import com.shop.authservice.repository.UserRepository;
import com.shop.authservice.service.PasswordResetEmailSender;
import com.shop.authservice.service.UserService;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.keycloak.client.KeycloakAdminClient;
import com.shop.common.keycloak.client.KeycloakTokenClient;
import com.shop.common.logging.LogPerformance;
import com.shop.common.security.jwt.AuthenticatedUser;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class UserServiceImpl implements UserService {

    private static final Logger log = LoggerFactory.getLogger(UserServiceImpl.class);

    private static final String KEYCLOAK_COMPENSATION_FAILURES = "auth.keycloak.compensation.failures";
    private static final Set<String> USERNAME_UNIQUE_CONSTRAINTS = Set.of("unique_username_active", "users_user_name_key", "users_username_key");
    private static final Set<String> EMAIL_UNIQUE_CONSTRAINTS = Set.of("unique_email_active", "users_email_key");
    private static final Set<String> PHONE_UNIQUE_CONSTRAINTS = Set.of("unique_phone_active", "users_phone_number_key");

    private static final Set<String> ALLOWED_SORT_FIELDS = Set.of(
        "id", "username", "email", "phone", "fullName", "createdAt", "updatedAt"
    );

    private final UserRepository userRepository;
    private final RoleRepository roleRepository;
    private final UserMapper userMapper;
    private final KeycloakAdminClient keycloakAdminClient;
    private final KeycloakTokenClient keycloakTokenClient;
    private final PasswordResetTokenRepository passwordResetTokenRepository;
    private final PasswordResetEmailSender passwordResetEmailSender;
    private final MeterRegistry meterRegistry;

    @Override
    @LogPerformance(title = "Register user")
    public UserResponse register(RegisterRequest request) {
        validateUniqueConstraints(request);

        User user = buildUserFromRequest(request, null);
        try {
            userRepository.saveAndFlush(user);
        } catch (DataIntegrityViolationException e) {
            throw conflictForDuplicate(e, request.username(), request.email(), request.phone());
        }

        String keycloakUserId;
        try {
            keycloakUserId = createKeycloakUser(request);
        } catch (RuntimeException e) {
            rollbackLocalUser(user.getId());
            throw e;
        }

        user.setKeycloakUserId(keycloakUserId);
        User saved = userRepository.save(user);
        return userMapper.toResponse(saved);
    }

    private BusinessException conflictForDuplicate(DataIntegrityViolationException e, String username, String email, String phone) {
        String detail = rootMessage(e);
        if (containsAny(detail, USERNAME_UNIQUE_CONSTRAINTS)) {
            return BusinessException.conflict("auth.username.exists", username);
        }
        if (containsAny(detail, EMAIL_UNIQUE_CONSTRAINTS)) {
            return BusinessException.conflict("auth.email.exists", email);
        }
        if (containsAny(detail, PHONE_UNIQUE_CONSTRAINTS)) {
            return BusinessException.conflict("auth.phone.exists", phone);
        }
        return BusinessException.conflict("error.conflict");
    }

    private static boolean containsAny(String detail, Set<String> constraints) {
        return constraints.stream().anyMatch(detail::contains);
    }

    private String rootMessage(Throwable throwable) {
        Throwable root = throwable;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        return String.valueOf(root.getMessage()).toLowerCase();
    }

    private void rollbackLocalUser(UUID userId) {
        try {
            userRepository.deleteById(userId);
        } catch (Exception e) {
            log.error("Failed to roll back the local user {} after the Keycloak user could not be created", userId, e);
        }
    }

    @Override
    @Transactional
    public UserResponse update(UUID userId, UpdateUserRequest request) {
        User user = findUserOrThrow(userId);
        String previousEmail = user.getEmail();
        String requestedEmail = request.email();
        boolean emailChanged = requestedEmail != null && !requestedEmail.equals(previousEmail);
        if (emailChanged && user.getKeycloakUserId() != null) {
            keycloakAdminClient.updateUserEmail(user.getKeycloakUserId(), requestedEmail);
        }
        updateUserFields(user, request);
        User saved;
        try {
            saved = userRepository.save(user);
            userRepository.flush();
        } catch (RuntimeException e) {
            if (emailChanged && user.getKeycloakUserId() != null) {
                revertKeycloakEmail(userId, user.getKeycloakUserId(), previousEmail);
            }
            if (e instanceof DataIntegrityViolationException integrityViolation) {
                throw conflictForDuplicate(integrityViolation, user.getUsername(), user.getEmail(), user.getPhone());
            }
            throw e;
        }
        return userMapper.toResponse(saved);
    }

    @Override
    public String changePassword(ChangePasswordRequest request) {
        validatePasswordMatch(request);

        User currentUser = getCurrentAuthenticatedUser();
        String username = currentUser.getUsername();

        verifyOldPassword(username, request.oldPassword());

        keycloakAdminClient.resetUserPassword(
                currentUser.getKeycloakUserId(),
                request.newPassword(),
                false
        );
        revokeSessions(currentUser.getKeycloakUserId());

        return "Password changed successfully";
    }

    @Override
    public String delete(UUID id, String deletedBy) {
        User user = findUserOrThrow(id);
        String keycloakUserId = user.getKeycloakUserId();
        keycloakAdminClient.disableUser(keycloakUserId);
        int affected;
        try {
            affected = userRepository.softDelete(id, deletedBy);
        } catch (RuntimeException e) {
            revertKeycloakState(id, keycloakUserId, true);
            throw e;
        }
        if (affected == 0) {
            revertKeycloakState(id, keycloakUserId, true);
            throw BusinessException.notFound("auth.user.not.found.for.update", id);
        }
        return "User deleted successfully";
    }

    @Override
    public String restore(UUID id) {
        User user = userRepository.findByIdIncludingDeleted(id)
                .orElseThrow(() -> BusinessException.notFound("auth.user.not.found.for.update", id));
        String keycloakUserId = user.getKeycloakUserId();
        keycloakAdminClient.enableUser(keycloakUserId);
        int affected;
        try {
            affected = userRepository.restore(id);
        } catch (RuntimeException e) {
            revertKeycloakState(id, keycloakUserId, false);
            throw e;
        }
        if (affected == 0) {
            revertKeycloakState(id, keycloakUserId, false);
            throw BusinessException.notFound("auth.user.not.found.for.update", id);
        }
        return "User restored successfully";
    }

    @Override
    @Transactional(readOnly = true)
    public UserResponse findById(UUID userId) {
        return userMapper.toResponse(findUserOrThrow(userId));
    }

    @Override
    @Transactional(readOnly = true)
    public UserResponse findByUsername(String userName) {
        User user = userRepository.findByUsername(userName)
                .orElseThrow(() -> BusinessException.notFound("auth.user.not.found.with.username", userName));
        return userMapper.toResponse(user);
    }

    @Override
    @Transactional(readOnly = true)
    public UUID resolvePlatformUserId(String identityProviderUserId) {
        return userRepository.findByKeycloakUserId(identityProviderUserId)
                .map(User::getId)
                .orElseThrow(() -> BusinessException.notFound("auth.user.not.found.for.user.id", identityProviderUserId));
    }

    @Override
    @LogPerformance(title = "List users")
    @Transactional(readOnly = true)
    public Page<UserResponse> findAllUsers(int page, int size, String sortBy, String sortOrder) {
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), 100);
        String safeSortBy = (sortBy != null && ALLOWED_SORT_FIELDS.contains(sortBy)) ? sortBy : "id";
        Sort.Direction direction = "DESC".equalsIgnoreCase(sortOrder) ? Sort.Direction.DESC : Sort.Direction.ASC;
        Sort sort = Sort.by(direction, safeSortBy);
        PageRequest pageRequest = PageRequest.of(safePage, safeSize, sort);
        return userRepository.findAll(pageRequest).map(userMapper::toResponse);
    }

    private void validateUniqueConstraints(RegisterRequest request) {
        if (userRepository.existsByUsername(request.username())) {
            throw BusinessException.conflict("auth.username.exists", request.username());
        }
        if (userRepository.existsByEmail(request.email())) {
            throw BusinessException.conflict("auth.email.exists", request.email());
        }
        if (userRepository.existsByPhone(request.phone())) {
            throw BusinessException.conflict("auth.phone.exists", request.phone());
        }
    }

    private String createKeycloakUser(RegisterRequest request) {
        List<String> roles = extractRoles(request.roles()).stream().map(RoleName::name).toList();
        return keycloakAdminClient.createUser(
                request.username(),
                request.email(),
                request.fullName(),
                request.password(),
                roles
        );
    }

    private static final Set<String> SELF_REGISTRATION_ALLOWED_ROLES = Set.of("USER");

    private List<RoleName> extractRoles(Set<String> requestedRoles) {
        if (requestedRoles == null || requestedRoles.isEmpty()) {
            return List.of(RoleName.USER);
        }
        List<RoleName> allowed = requestedRoles.stream()
                .map(String::trim)
                .filter(role -> !role.isBlank())
                .filter(SELF_REGISTRATION_ALLOWED_ROLES::contains)
                .map(RoleName::valueOf)
                .distinct()
                .toList();
        if (allowed.isEmpty()) {
            return List.of(RoleName.USER);
        }
        return allowed;
    }

    private User buildUserFromRequest(RegisterRequest request, String keycloakUserId) {
        User user = userMapper.toEntity(request);
        user.setKeycloakUserId(keycloakUserId);
        user.setRoles(resolveRoles(request.roles()));
        return user;
    }

    private Set<Role> resolveRoles(Set<String> requestedRoles) {
        List<RoleName> roleNames = extractRoles(requestedRoles);
        return roleRepository.findByNameIn(roleNames);
    }

    private void rollbackKeycloakUser(String keycloakUserId) {
        try {
            keycloakAdminClient.deleteUser(keycloakUserId);
        } catch (Exception e) {
            log.error("Failed to roll back Keycloak user {}", keycloakUserId, e);
        }
    }

    private User findUserOrThrow(UUID userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> BusinessException.notFound("auth.user.not.found.for.update", userId));
    }

    private void updateUserFields(User user, UpdateUserRequest request) {
        if (request.fullName() != null) {
            user.setFullName(request.fullName());
        }
        if (request.email() != null) {
            user.setEmail(request.email());
        }
        if (request.gender() != null) {
            user.setGender(request.gender());
        }
        if (request.phone() != null) {
            user.setPhone(request.phone());
        }
        if (request.avatar() != null) {
            user.setAvatar(request.avatar());
        }
    }

    private void validatePasswordMatch(ChangePasswordRequest request) {
        if (!request.newPassword().equals(request.confirmPassword())) {
            throw BusinessException.badRequest("auth.password.mismatch");
        }
    }

    private User getCurrentAuthenticatedUser() {
        AuthenticatedUser authenticatedUser = AuthenticatedUser.requireCurrent();
        String username = authenticatedUser.username();

        return userRepository.findByUsername(username)
                .orElseThrow(() -> BusinessException.notFound("auth.user.not.found.with.username", username));
    }

    private void verifyOldPassword(String username, String oldPassword) {
        boolean isValid = keycloakTokenClient.verifyCredentials(username, oldPassword);
        if (!isValid) {
            throw BusinessException.unauthorized("auth.invalid.credentials");
        }
    }

    @Override
    public void forgotPassword(String email) {
        if (email == null || email.isBlank()) {
            return;
        }
        var userOpt = userRepository.findByEmail(email.trim());
        if (userOpt.isEmpty()) {
            meterRegistry.counter("auth.password.reset.request", "outcome", "unknown_account").increment();
            log.info("Password reset request processed");
            return;
        }
        User user = userOpt.get();
        String rawToken = UUID.randomUUID().toString().replace("-", "");
        String tokenHash = hashToken(rawToken);

        passwordResetTokenRepository.deleteByUserId(user.getId());

        PasswordResetToken resetToken = PasswordResetToken.builder()
                .userId(user.getId())
                .tokenHash(tokenHash)
                .expiresAt(Instant.now().plus(15, ChronoUnit.MINUTES))
                .used(false)
                .createdAt(Instant.now())
                .build();
        passwordResetTokenRepository.save(resetToken);
        try {
            passwordResetEmailSender.sendResetEmail(user.getEmail(), user.getUsername(), rawToken);
        } catch (RuntimeException e) {
            discardResetToken(user.getId());
            throw e;
        }
        meterRegistry.counter("auth.password.reset.request", "outcome", "dispatched").increment();
        log.info("Password reset request processed");
    }

    @Override
    public String resetPassword(ResetPasswordRequest request) {
        if (!request.newPassword().equals(request.confirmPassword())) {
            throw BusinessException.badRequest("auth.password.mismatch");
        }
        String tokenHash = hashToken(request.token());
        PasswordResetToken resetToken = passwordResetTokenRepository
                .findByTokenHashAndUsedFalse(tokenHash)
                .orElseThrow(() -> BusinessException.badRequest("auth.token.invalid.or.expired"));

        if (resetToken.isExpired()) {
            throw BusinessException.badRequest("auth.token.invalid.or.expired");
        }

        User user = userRepository.findById(resetToken.getUserId())
                .orElseThrow(() -> BusinessException.notFound("auth.user.not.found", resetToken.getUserId()));

        if (passwordResetTokenRepository.consumeIfUnused(tokenHash) != 1) {
            throw BusinessException.badRequest("auth.token.invalid.or.expired");
        }

        keycloakAdminClient.resetUserPassword(user.getKeycloakUserId(), request.newPassword(), false);
        revokeSessions(user.getKeycloakUserId());

        log.info("Password successfully reset for user {}", user.getUsername());
        return "Password reset successfully";
    }

    private void recordCompensationFailure(String compensation) {
        meterRegistry.counter(KEYCLOAK_COMPENSATION_FAILURES, "compensation", compensation).increment();
    }

    private void revertKeycloakEmail(UUID userId, String keycloakUserId, String previousEmail) {
        try {
            keycloakAdminClient.updateUserEmail(keycloakUserId, previousEmail);
        } catch (RuntimeException revertFailure) {
            recordCompensationFailure("user_email_update");
            log.error("Email change failed for user {} and Keycloak could not be reverted", userId, revertFailure);
        }
    }

    private void discardResetToken(UUID userId) {
        try {
            passwordResetTokenRepository.deleteByUserId(userId);
        } catch (RuntimeException e) {
            log.error("Password reset email failed and the reset token for user {} could not be discarded", userId, e);
        }
    }

    private void revertKeycloakState(UUID userId, String keycloakUserId, boolean wasEnabled) {
        try {
            if (wasEnabled) {
                keycloakAdminClient.enableUser(keycloakUserId);
            } else {
                keycloakAdminClient.disableUser(keycloakUserId);
            }
        } catch (RuntimeException e) {
            recordCompensationFailure(wasEnabled ? "user_delete" : "user_restore");
            log.error("Local state change failed for user {} and Keycloak account {} could not be reverted",
                    userId, keycloakUserId, e);
        }
    }

    private void revokeSessions(String keycloakUserId) {
        try {
            keycloakAdminClient.logoutUser(keycloakUserId);
        } catch (RuntimeException ex) {
            log.error("Password changed but the existing sessions could not be revoked for user {} - "
                    + "previously issued refresh tokens may still be usable", keycloakUserId, ex);
        }
    }

    private String hashToken(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }
}
