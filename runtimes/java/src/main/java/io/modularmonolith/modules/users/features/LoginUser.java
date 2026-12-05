package io.modularmonolith.modules.users.features;

import io.modularmonolith.common.application.ICommand;
import io.modularmonolith.common.application.ValidationSupport;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import io.modularmonolith.common.infrastructure.Argon2idPasswordHasher;
import io.modularmonolith.common.infrastructure.AppJwtCodec;
import io.modularmonolith.common.presentation.ApiResults;
import io.modularmonolith.modules.users.database.UserRepository;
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

/** The LoginUser use case: its request types, handler, endpoint and event handlers. */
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

    public static record LoginUserCommand(String email, String password) implements ICommand<AuthTokenResponse> {
    }

    public static final class LoginUserCommandHandler {
        private final UserRepository userRepo;
        private final UserRepository readQueries;
        private final Argon2idPasswordHasher hasher;
        private final AppJwtCodec jwtProvider;
        private final UsersDb uow;

        public LoginUserCommandHandler(
                UserRepository userRepo,
                UserRepository readQueries,
                Argon2idPasswordHasher hasher,
                AppJwtCodec jwtProvider,
                UsersDb uow) {
            this.userRepo = userRepo;
            this.readQueries = readQueries;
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
            Optional<User> found = userRepo.getByEmail(email);
            if (found.isEmpty()) {
                hasher.verifyDummy(cmd.password());
                return Result.failure(UserErrors.INVALID_CREDENTIALS);
            }
            User user = found.get();
            if (user.passwordHash() == null || user.passwordHash().isBlank()) {
                hasher.verifyDummy(cmd.password());
                return Result.failure(UserErrors.INVALID_CREDENTIALS);
            }
            if (!hasher.verify(cmd.password(), user.passwordHash())) {
                return Result.failure(UserErrors.INVALID_CREDENTIALS);
            }
            if (!user.isActive()) {
                return Result.failure(UserErrors.DEACTIVATED);
            }
            if (hasher.needsRehash(user.passwordHash())) {
                String upgraded = hasher.hash(cmd.password());
                uow.inTransaction(() -> {
                    user.upgradePasswordHash(upgraded);
                    userRepo.update(user);
                    return null;
                });
            }

            List<String> roles = user.roles().stream().map(Role::name).sorted().toList();
            String token = jwtProvider.createToken(user.id(), user.identityId(), user.email(), roles);
            List<String> perms = readQueries.findActivePermissions(user.identityId())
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

        private final UserRepository readQueries;

        private final LoginUserCommandHandler loginHandler;

        public LoginUserEndpoint(UserRepository readQueries, LoginUserCommandHandler loginHandler) {
            this.readQueries = readQueries;
            this.loginHandler = loginHandler;
        }

        @PostMapping("/api/users/login")
        public ResponseEntity<Object> login(@RequestBody LoginPayload body) {
            if (readQueries.isOidcAuthMode()) {
                return ApiResults.problem(UserErrors.LOCAL_AUTH_DISABLED_LOGIN);
            }
            return ApiResults.ok(loginHandler.handle(new LoginUserCommand(body.email(), body.password())));
        }
    }
}
