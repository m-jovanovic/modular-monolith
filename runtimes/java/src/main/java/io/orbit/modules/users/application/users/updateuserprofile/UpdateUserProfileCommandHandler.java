package io.orbit.modules.users.application.users.updateuserprofile;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.users.domain.abstractions.IUsersUnitOfWork;
import io.orbit.modules.users.domain.users.IUserRepository;
import io.orbit.modules.users.domain.users.User;
import io.orbit.modules.users.domain.users.UserErrors;
import java.util.Optional;

public final class UpdateUserProfileCommandHandler implements ICommandHandler<UpdateUserProfileCommand, Void> {
    private final IUserRepository userRepo;
    private final IDateTimeProvider clock;
    private final IUsersUnitOfWork uow;

    public UpdateUserProfileCommandHandler(
            IUserRepository userRepo,
            IDateTimeProvider clock,
            IUsersUnitOfWork uow) {
        this.userRepo = userRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
    public Result<Void> handle(UpdateUserProfileCommand cmd) {
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notEmptyUuid("UserId", cmd.userId())
                .notBlank("FirstName", cmd.firstName()).maxLength("FirstName", cmd.firstName(), 100)
                .notBlank("LastName", cmd.lastName()).maxLength("LastName", cmd.lastName(), 100)
                .build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }

        return uow.inTransaction(() -> {
            Optional<User> opt = userRepo.getById(cmd.userId());
            if (opt.isEmpty()) {
                return Result.failure(UserErrors.notFound(cmd.userId()));
            }
            User user = opt.get();
            Result<Void> updated = user.updateProfile(cmd.firstName(), cmd.lastName(), clock.utcNow());
            if (updated.isFailure()) {
                return updated;
            }
            userRepo.update(user);
            return Result.success();
        });
    }
}
