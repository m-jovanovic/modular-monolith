package io.orbit.modules.users.application.authentication.loginuser;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.users.application.abstractions.IUsersReadQueries;
import io.orbit.modules.users.domain.abstractions.IJwtProvider;
import io.orbit.modules.users.domain.abstractions.IPasswordHasher;
import io.orbit.modules.users.domain.abstractions.IUsersUnitOfWork;
import io.orbit.modules.users.domain.users.IUserRepository;
import io.orbit.modules.users.domain.users.Role;
import io.orbit.modules.users.domain.users.User;
import io.orbit.modules.users.domain.users.UserErrors;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

public final class LoginUserCommandHandler implements ICommandHandler<LoginUserCommand, AuthTokenResponse> {
    private final IUserRepository userRepo;
    private final IUsersReadQueries readQueries;
    private final IPasswordHasher hasher;
    private final IJwtProvider jwtProvider;
    private final IUsersUnitOfWork uow;

    public LoginUserCommandHandler(
            IUserRepository userRepo,
            IUsersReadQueries readQueries,
            IPasswordHasher hasher,
            IJwtProvider jwtProvider,
            IUsersUnitOfWork uow) {
        this.userRepo = userRepo;
        this.readQueries = readQueries;
        this.hasher = hasher;
        this.jwtProvider = jwtProvider;
        this.uow = uow;
    }

    @Override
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
