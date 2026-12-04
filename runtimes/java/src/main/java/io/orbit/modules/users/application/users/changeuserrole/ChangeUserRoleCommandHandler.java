package io.orbit.modules.users.application.users.changeuserrole;

import io.orbit.common.application.ICacheService;
import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.users.domain.abstractions.IUsersUnitOfWork;
import io.orbit.modules.users.domain.users.IUserRepository;
import io.orbit.modules.users.domain.users.Role;
import io.orbit.modules.users.domain.users.User;
import io.orbit.modules.users.domain.users.UserErrors;
import java.util.Optional;

public final class ChangeUserRoleCommandHandler implements ICommandHandler<ChangeUserRoleCommand, Void> {
    private final IUserRepository userRepo;
    private final ICacheService cache;
    private final IUsersUnitOfWork uow;

    public ChangeUserRoleCommandHandler(
            IUserRepository userRepo,
            ICacheService cache,
            IUsersUnitOfWork uow) {
        this.userRepo = userRepo;
        this.cache = cache;
        this.uow = uow;
    }

    @Override
    public Result<Void> handle(ChangeUserRoleCommand cmd) {
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notEmptyUuid("UserId", cmd.userId())
                .notBlank("RoleName", cmd.roleName()).maxLength("RoleName", cmd.roleName(), 50)
                .build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }

        Role role = Role.fromName(cmd.roleName());
        if (role == null) {
            return Result.failure(UserErrors.invalidRole(cmd.roleName()));
        }

        return uow.inTransaction(() -> {
            Optional<User> opt = userRepo.getById(cmd.userId());
            if (opt.isEmpty()) {
                return Result.failure(UserErrors.notFound(cmd.userId()));
            }
            User user = opt.get();
            user.setSingleRole(role);
            userRepo.update(user);
            cache.remove("auth:permissions:" + user.identityId());
            return Result.success();
        });
    }
}
