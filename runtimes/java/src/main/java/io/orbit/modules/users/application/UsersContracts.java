package io.orbit.modules.users.application;

import io.orbit.common.application.ICommand;
import io.orbit.common.application.IPermissionService;
import io.orbit.common.application.IQuery;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class UsersContracts {
    private UsersContracts() {
    }

    public record UserResponse(
            UUID id,
            String email,
            String firstName,
            String lastName,
            boolean isActive,
            Instant createdAtUtc,
            List<String> roles) {
    }

    public record AuthTokenResponse(
            String accessToken,
            UUID userId,
            String email,
            String firstName,
            String lastName,
            List<String> roles,
            List<String> permissions) {
    }

    public record RegisterUserCommand(
            String email,
            String password,
            String firstName,
            String lastName,
            String roleName) implements ICommand<UUID> {
    }

    public record ProvisionExternalUserCommand(
            String identityId,
            String email,
            String firstName,
            String lastName) implements ICommand<UUID> {
    }

    public record LoginUserCommand(String email, String password) implements ICommand<AuthTokenResponse> {
    }

    public record UpdateUserProfileCommand(UUID userId, String firstName, String lastName) implements ICommand<Void> {
    }

    public record ChangeUserRoleCommand(UUID userId, String roleName) implements ICommand<Void> {
    }

    public record GetUserQuery(UUID userId) implements IQuery<UserResponse> {
    }

    public record GetUsersQuery() implements IQuery<List<UserResponse>> {
    }

    public record GetUserPermissionsQuery(String identityId)
            implements IQuery<IPermissionService.PermissionsResponse> {
    }

    public interface IUsersReadQueries {
        boolean isOidcAuthMode();

        Optional<UserResponse> findUserById(UUID userId);

        List<UserResponse> findAllUsers();

        Optional<IPermissionService.PermissionsResponse> findActivePermissions(String identityId);
    }
}
