package io.orbit.modules.users.application.authentication.provisionexternaluser;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.users.domain.abstractions.IUsersUnitOfWork;
import io.orbit.modules.users.domain.users.IUserRepository;
import io.orbit.modules.users.domain.users.Role;
import io.orbit.modules.users.domain.users.User;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

public final class ProvisionExternalUserCommandHandler
        implements ICommandHandler<ProvisionExternalUserCommand, UUID> {
    private final IUserRepository userRepo;
    private final IDateTimeProvider clock;
    private final IUsersUnitOfWork uow;

    public ProvisionExternalUserCommandHandler(
            IUserRepository userRepo,
            IDateTimeProvider clock,
            IUsersUnitOfWork uow) {
        this.userRepo = userRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
    public Result<UUID> handle(ProvisionExternalUserCommand cmd) {
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notBlank("IdentityId", cmd.identityId()).maxLength("IdentityId", cmd.identityId(), 128)
                .notBlank("Email", cmd.email()).maxLength("Email", cmd.email(), 256)
                .notBlank("FirstName", cmd.firstName()).maxLength("FirstName", cmd.firstName(), 100)
                .notBlank("LastName", cmd.lastName()).maxLength("LastName", cmd.lastName(), 100)
                .build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }

        return uow.inTransaction(() -> {
            Optional<User> bySub = userRepo.getByIdentityId(cmd.identityId().trim());
            if (bySub.isPresent()) {
                return Result.success(bySub.get().id());
            }
            String email = cmd.email().trim().toLowerCase(Locale.ROOT);
            Optional<User> byEmail = userRepo.getByEmail(email);
            if (byEmail.isPresent()) {
                User existing = byEmail.get();
                existing.linkExternalIdentity(cmd.identityId());
                userRepo.update(existing);
                return Result.success(existing.id());
            }
            Result<User> created = User.createFromExternalIdentity(
                    cmd.identityId(), email, cmd.firstName(), cmd.lastName(), Role.CUSTOMER, clock.utcNow());
            if (created.isFailure()) {
                return Result.failure(created.error());
            }
            userRepo.insert(created.value());
            return Result.success(created.value().id());
        });
    }
}
