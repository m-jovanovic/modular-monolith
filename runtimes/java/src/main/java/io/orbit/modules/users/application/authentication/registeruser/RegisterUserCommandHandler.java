package io.orbit.modules.users.application.authentication.registeruser;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.users.domain.abstractions.IPasswordHasher;
import io.orbit.modules.users.domain.abstractions.IUsersUnitOfWork;
import io.orbit.modules.users.domain.users.IUserRepository;
import io.orbit.modules.users.domain.users.Role;
import io.orbit.modules.users.domain.users.User;
import io.orbit.modules.users.domain.users.UserErrors;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

public final class RegisterUserCommandHandler implements ICommandHandler<RegisterUserCommand, UUID> {
    private final IUserRepository userRepo;
    private final IPasswordHasher hasher;
    private final IDateTimeProvider clock;
    private final IUsersUnitOfWork uow;

    public RegisterUserCommandHandler(
            IUserRepository userRepo,
            IPasswordHasher hasher,
            IDateTimeProvider clock,
            IUsersUnitOfWork uow) {
        this.userRepo = userRepo;
        this.hasher = hasher;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
    public Result<UUID> handle(RegisterUserCommand cmd) {
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notBlank("Email", cmd.email()).email("Email", cmd.email()).maxLength("Email", cmd.email(), 256)
                .notBlank("Password", cmd.password()).minLength("Password", cmd.password(), 8).maxLength("Password", cmd.password(), 128)
                .notBlank("FirstName", cmd.firstName()).maxLength("FirstName", cmd.firstName(), 100)
                .notBlank("LastName", cmd.lastName()).maxLength("LastName", cmd.lastName(), 100)
                .build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }

        String normalizedEmail = cmd.email().trim().toLowerCase(Locale.ROOT);
        Role role = (cmd.roleName() == null || cmd.roleName().isBlank())
                ? Role.CUSTOMER
                : Role.fromName(cmd.roleName());
        if (role == null) {
            return Result.failure(UserErrors.invalidRole(cmd.roleName()));
        }

        String pwdHash = hasher.hash(cmd.password());
        return uow.inTransaction(() -> {
            if (userRepo.existsByEmail(normalizedEmail)) {
                return Result.failure(UserErrors.EMAIL_ALREADY_IN_USE);
            }
            Result<User> created = User.create(normalizedEmail, cmd.firstName(), cmd.lastName(), pwdHash, role, clock.utcNow());
            if (created.isFailure()) {
                return Result.failure(created.error());
            }
            userRepo.insert(created.value());
            return Result.success(created.value().id());
        });
    }
}
