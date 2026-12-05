package io.orbit.modules.users.features;

import io.orbit.common.application.ICommand;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.common.application.IPermissionService;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.OrbitAuthContext;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.users.contracts.UserProfileUpdatedIntegrationEvent;
import io.orbit.modules.users.database.UserRepository;
import io.orbit.modules.users.database.UsersDb;
import io.orbit.modules.users.domain.users.User;
import io.orbit.modules.users.domain.users.UserErrors;
import io.orbit.modules.users.domain.users.UserProfileUpdatedDomainEvent;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The UpdateUserProfile use case: its request types, handler, endpoint and event handlers. */
public final class UpdateUserProfile {
    private UpdateUserProfile() {
    }

    public static record UpdateUserProfileCommand(UUID userId, String firstName, String lastName) implements ICommand<Void> {
    }

    public static final class UpdateUserProfileCommandHandler {
        private final UserRepository userRepo;
        private final IDateTimeProvider clock;
        private final UsersDb uow;

        public UpdateUserProfileCommandHandler(
                UserRepository userRepo,
                IDateTimeProvider clock,
                UsersDb uow) {
            this.userRepo = userRepo;
            this.clock = clock;
            this.uow = uow;
        }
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

    public static final class UserProfileUpdatedDomainEventHandler
            implements IDomainEventHandler<UserProfileUpdatedDomainEvent> {
        private final IEventBus eventBus;

        public UserProfileUpdatedDomainEventHandler(IEventBus eventBus) {
            this.eventBus = eventBus;
        }

        @Override
        public Class<UserProfileUpdatedDomainEvent> eventType() {
            return UserProfileUpdatedDomainEvent.class;
        }

        @Override
        public void handle(UserProfileUpdatedDomainEvent ev) {
            eventBus.publish(new UserProfileUpdatedIntegrationEvent(
                    ev.id(), ev.occurredOnUtc(), ev.userId(), ev.firstName(), ev.lastName()));
        }
    }

    @RestController
    public static final class UpdateUserProfileEndpoint {
        public record ProfilePayload(String firstName, String lastName) {
        }

        private final UpdateUserProfileCommandHandler updateProfileHandler;

        public UpdateUserProfileEndpoint(UpdateUserProfileCommandHandler updateProfileHandler) {
            this.updateProfileHandler = updateProfileHandler;
        }

        @PutMapping("/api/users/me/profile")
        @RequirePermission("users:read")
        public ResponseEntity<Object> editProfile(HttpServletRequest req, @RequestBody ProfilePayload body) {
            IPermissionService.AuthenticatedUser caller = OrbitAuthContext.currentUser(req);
            if (caller == null) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
            }
            return ApiResults.noContent(updateProfileHandler.handle(new UpdateUserProfileCommand(caller.userId(), body.firstName(), body.lastName())));
        }
    }
}
