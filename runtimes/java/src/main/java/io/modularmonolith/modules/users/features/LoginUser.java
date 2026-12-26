package io.modularmonolith.modules.users.features;

import io.modularmonolith.common.AppEnvironmentConfig;
import io.modularmonolith.common.ValidationSupport;
import io.modularmonolith.common.auth.AppJwtCodec;
import io.modularmonolith.common.auth.Argon2idPasswordHasher;
import io.modularmonolith.common.auth.IPermissionService.PermissionsResponse;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import io.modularmonolith.common.web.ApiResults;
import io.modularmonolith.modules.users.database.UsersDb;
import io.modularmonolith.modules.users.domain.users.Role;
import io.modularmonolith.modules.users.domain.users.User;
import io.modularmonolith.modules.users.domain.users.UserErrors;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

public final class LoginUser {
    private LoginUser() {
    }

    public static record AuthTokenResponse(
            String accessToken,
            UUID userId,
            String email,
            String firstName,
            String lastName,
            List<String> roles,
            List<String> permissions) {
    }

    public static record LoginUserCommand(String email, String password) {
    }

    public static final class LoginUserCommandHandler {
        private final Argon2idPasswordHasher hasher;
        private final AppJwtCodec jwtProvider;
        private final UsersDb uow;

        public LoginUserCommandHandler(Argon2idPasswordHasher hasher, AppJwtCodec jwtProvider, UsersDb uow) {
            this.hasher = hasher;
            this.jwtProvider = jwtProvider;
            this.uow = uow;
        }
        public Result<AuthTokenResponse> handle(LoginUserCommand cmd) {
            Optional<ValidationDomainError> err = ValidationSupport.create()
                    .notBlank("Email", cmd.email()).email("Email", cmd.email())
                    .notBlank("Password", cmd.password())
                    .build();
            if (err.isPresent()) {
                return Result.failure(err.get());
            }

            String email = cmd.email().trim().toLowerCase(Locale.ROOT);
            Optional<User> found = uow.getByEmail(email);
            if (found.isEmpty() || found.get().passwordHash() == null || found.get().passwordHash().isBlank()) {
                hasher.verifyDummy(cmd.password());
                return Result.failure(UserErrors.INVALID_CREDENTIALS);
            }
            User user = found.get();
            if (!hasher.verify(cmd.password(), user.passwordHash())) {
                return Result.failure(UserErrors.INVALID_CREDENTIALS);
            }
            if (!user.isActive()) {
                return Result.failure(UserErrors.DEACTIVATED);
            }

            Optional<PermissionsResponse> permissions = uow.findActivePermissions(user.identityId());
            if (permissions.isEmpty()) {
                // An active user without grants is different from one disabled during password verification.
                Optional<User> current = uow.getByIdentityId(user.identityId());
                if (current.isEmpty() || !current.get().id().equals(user.id()) || !current.get().isActive()) {
                    return Result.failure(UserErrors.DEACTIVATED);
                }
                user = current.get();
            }
            List<String> roles = user.roles().stream().map(Role::name).sorted().toList();
            String token = jwtProvider.createToken(user.id(), user.identityId(), user.email(), roles);
            List<String> perms = permissions
                    .map(p -> p.permissions().stream().sorted().toList())
                    .orElse(List.of());

            return Result.success(new AuthTokenResponse(
                    token, user.id(), user.email(), user.firstName(), user.lastName(), roles, perms));
        }
    }

    @RestController
    public static final class LoginUserEndpoint {
        public record LoginPayload(String email, String password) {
        }

        private final AppEnvironmentConfig config;
        private final LoginUserCommandHandler loginHandler;

        public LoginUserEndpoint(AppEnvironmentConfig config, LoginUserCommandHandler loginHandler) {
            this.config = config;
            this.loginHandler = loginHandler;
        }

        @PostMapping("/api/users/login")
        public ResponseEntity<Object> login(@RequestBody LoginPayload body) {
            if (config.isOidcMode()) {
                return ApiResults.problem(UserErrors.LOCAL_AUTH_DISABLED_LOGIN);
            }
            return ApiResults.ok(loginHandler.handle(new LoginUserCommand(body.email(), body.password())));
        }
    }
}
