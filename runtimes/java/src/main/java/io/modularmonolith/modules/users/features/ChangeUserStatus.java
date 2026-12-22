package io.modularmonolith.modules.users.features;

import io.modularmonolith.common.ValidationSupport;
import io.modularmonolith.common.auth.InMemoryCache;
import io.modularmonolith.common.auth.RequirePermission;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import io.modularmonolith.common.web.ApiResults;
import io.modularmonolith.modules.users.database.UsersDb;
import io.modularmonolith.modules.users.domain.users.User;
import io.modularmonolith.modules.users.domain.users.UserErrors;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The ChangeUserStatus use case: its request types, handler, endpoint and event handlers. */
public final class ChangeUserStatus {
    private ChangeUserStatus() {
    }

    public static record ChangeUserStatusCommand(UUID userId, Boolean isActive) {
    }

    /** Deactivates a user, who can then neither sign in nor use a token they already have, or activates them again. */
    public static final class ChangeUserStatusCommandHandler {
        private final InMemoryCache cache;
        private final UsersDb uow;

        public ChangeUserStatusCommandHandler(InMemoryCache cache, UsersDb uow) {
            this.cache = cache;
            this.uow = uow;
        }
        public Result<Void> handle(ChangeUserStatusCommand cmd) {
            Optional<ValidationDomainError> err = ValidationSupport.create()
                    .notEmptyUuid("UserId", cmd.userId())
                    .notNull("IsActive", cmd.isActive())
                    .build();
            if (err.isPresent()) {
                return Result.failure(err.get());
            }

            boolean active = cmd.isActive();
            Result<String> changed = uow.inTransaction(() -> {
                boolean otherAdministrators = uow.lockOtherAdministrators(cmd.userId());
                Optional<User> opt = uow.getById(cmd.userId());
                if (opt.isEmpty()) {
                    return Result.<String>failure(UserErrors.notFound(cmd.userId()));
                }
                User user = opt.get();
                if (!active && user.isActiveAdministrator() && !otherAdministrators) {
                    return Result.<String>failure(UserErrors.LAST_ADMINISTRATOR);
                }
                user.setActive(active);
                uow.update(user);
                return Result.success(user.identityId());
            });
            if (changed.isFailure()) {
                return Result.failure(changed.error());
            }
            // Evicted after the commit: before it, a concurrent request would read and re-cache the old permissions.
            cache.remove("auth:permissions:" + changed.value());
            return Result.success();
        }
    }

    @RestController
    public static final class ChangeUserStatusEndpoint {
        public record StatusPayload(Boolean isActive) {
        }

        private final ChangeUserStatusCommandHandler changeStatusHandler;

        public ChangeUserStatusEndpoint(ChangeUserStatusCommandHandler changeStatusHandler) {
            this.changeStatusHandler = changeStatusHandler;
        }

        @PutMapping("/api/users/{id}/status")
        @RequirePermission("users:modify")
        public ResponseEntity<Object> changeStatus(@PathVariable("id") UUID id, @RequestBody StatusPayload body) {
            return ApiResults.noContent(changeStatusHandler.handle(new ChangeUserStatusCommand(id, body.isActive())));
        }
    }
}
