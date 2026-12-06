package io.modularmonolith.modules.users.features;

import io.modularmonolith.common.application.ICommand;
import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.ValidationSupport;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import io.modularmonolith.modules.users.database.UserRepository;
import io.modularmonolith.modules.users.database.UsersDb;
import io.modularmonolith.modules.users.domain.users.Role;
import io.modularmonolith.modules.users.domain.users.User;
import io.modularmonolith.modules.users.domain.users.UserErrors;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/** The ProvisionExternalUser use case: its request types, handler, endpoint and event handlers. */
public final class ProvisionExternalUser {
    private ProvisionExternalUser() {
    }

    public static record ProvisionExternalUserCommand(
            String identityId,
            String email,
            String firstName,
            String lastName) implements ICommand<UUID> {
    }

    public static final class ProvisionExternalUserCommandHandler {
        private final UserRepository userRepo;
        private final IDateTimeProvider clock;
        private final UsersDb uow;

        public ProvisionExternalUserCommandHandler(
                UserRepository userRepo,
                IDateTimeProvider clock,
                UsersDb uow) {
            this.userRepo = userRepo;
            this.clock = clock;
            this.uow = uow;
        }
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
                    return Result.failure(UserErrors.EMAIL_ALREADY_IN_USE);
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
}
