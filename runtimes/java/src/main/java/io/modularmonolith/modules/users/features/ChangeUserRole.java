package io.modularmonolith.modules.users.features;

import io.modularmonolith.common.application.ICacheService;
import io.modularmonolith.common.application.ICommand;
import io.modularmonolith.common.application.ValidationSupport;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import io.modularmonolith.common.presentation.ApiResults;
import io.modularmonolith.common.presentation.RequirePermission;
import io.modularmonolith.modules.users.database.UserRepository;
import io.modularmonolith.modules.users.database.UsersDb;
import io.modularmonolith.modules.users.domain.users.Role;
import io.modularmonolith.modules.users.domain.users.User;
import io.modularmonolith.modules.users.domain.users.UserErrors;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The ChangeUserRole use case: its request types, handler, endpoint and event handlers. */
public final class ChangeUserRole {
    private ChangeUserRole() {
    }

    public static record ChangeUserRoleCommand(UUID userId, String roleName) implements ICommand<Void> {
    }

    public static final class ChangeUserRoleCommandHandler {
        private final UserRepository userRepo;
        private final ICacheService cache;
        private final UsersDb uow;

        public ChangeUserRoleCommandHandler(
                UserRepository userRepo,
                ICacheService cache,
                UsersDb uow) {
            this.userRepo = userRepo;
            this.cache = cache;
            this.uow = uow;
        }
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

    @RestController
    public static final class ChangeUserRoleEndpoint {
        public record RolePayload(String roleName) {
        }

        private final ChangeUserRoleCommandHandler changeRoleHandler;

        public ChangeUserRoleEndpoint(ChangeUserRoleCommandHandler changeRoleHandler) {
            this.changeRoleHandler = changeRoleHandler;
        }

        @PutMapping("/api/users/{id}/role")
        @RequirePermission("users:modify")
        public ResponseEntity<Object> assignRole(@PathVariable("id") UUID id, @RequestBody RolePayload body) {
            return ApiResults.noContent(changeRoleHandler.handle(new ChangeUserRoleCommand(id, body.roleName())));
        }
    }
}
