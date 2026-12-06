package io.modularmonolith.modules.users.features;

import io.modularmonolith.common.application.ICommand;
import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.IDomainEventHandler;
import io.modularmonolith.common.application.IEventBus;
import io.modularmonolith.common.application.AppException;
import io.modularmonolith.common.application.ValidationSupport;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import io.modularmonolith.common.infrastructure.Argon2idPasswordHasher;
import io.modularmonolith.common.presentation.ApiResults;
import io.modularmonolith.modules.users.contracts.UserRegisteredIntegrationEvent;
import io.modularmonolith.modules.users.database.UserRepository;
import io.modularmonolith.modules.users.database.UsersDb;
import io.modularmonolith.modules.users.domain.users.Role;
import io.modularmonolith.modules.users.domain.users.User;
import io.modularmonolith.modules.users.domain.users.UserErrors;
import io.modularmonolith.modules.users.domain.users.UserRegisteredDomainEvent;
import io.modularmonolith.modules.users.features.GetUser.GetUserQuery;
import io.modularmonolith.modules.users.features.GetUser.GetUserQueryHandler;
import io.modularmonolith.modules.users.features.GetUser.UserResponse;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The RegisterUser use case: its request types, handler, endpoint and event handlers. */
public final class RegisterUser {
    private RegisterUser() {
    }

    public static record RegisterUserCommand(
            String email,
            String password,
            String firstName,
            String lastName,
            String roleName) implements ICommand<UUID> {
    }

    public static final class RegisterUserCommandHandler {
        private final UserRepository userRepo;
        private final Argon2idPasswordHasher hasher;
        private final IDateTimeProvider clock;
        private final UsersDb uow;

        public RegisterUserCommandHandler(
                UserRepository userRepo,
                Argon2idPasswordHasher hasher,
                IDateTimeProvider clock,
                UsersDb uow) {
            this.userRepo = userRepo;
            this.hasher = hasher;
            this.clock = clock;
            this.uow = uow;
        }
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

    public static final class UserRegisteredDomainEventHandler implements IDomainEventHandler<UserRegisteredDomainEvent> {
        private final GetUserQueryHandler getUserHandler;
        private final IEventBus eventBus;

        public UserRegisteredDomainEventHandler(GetUserQueryHandler getUserHandler, IEventBus eventBus) {
            this.getUserHandler = getUserHandler;
            this.eventBus = eventBus;
        }

        @Override
        public Class<UserRegisteredDomainEvent> eventType() {
            return UserRegisteredDomainEvent.class;
        }

        @Override
        public void handle(UserRegisteredDomainEvent ev) {
            Result<UserResponse> loaded = getUserHandler.handle(new GetUserQuery(ev.userId()));
            if (loaded.isFailure()) {
                throw new AppException("GetUserQuery", loaded.error());
            }
            UserResponse u = loaded.value();
            eventBus.publish(new UserRegisteredIntegrationEvent(
                    ev.id(), ev.occurredOnUtc(), u.id(), u.email(), u.firstName(), u.lastName()));
        }
    }

    @RestController
    public static final class RegisterUserEndpoint {
        public record RegisterPayload(String email, String password, String firstName, String lastName) {
        }

        private final UserRepository readQueries;

        private final RegisterUserCommandHandler registerHandler;

        public RegisterUserEndpoint(UserRepository readQueries, RegisterUserCommandHandler registerHandler) {
            this.readQueries = readQueries;
            this.registerHandler = registerHandler;
        }

        @PostMapping("/api/users/register")
        public ResponseEntity<Object> register(@RequestBody RegisterPayload body) {
            if (readQueries.isOidcAuthMode()) {
                return ApiResults.problem(UserErrors.LOCAL_AUTH_DISABLED_REGISTER);
            }
            Result<UUID> res = registerHandler.handle(new RegisterUserCommand(
                    body.email(), body.password(), body.firstName(), body.lastName(), null));
            return res.match(
                    id -> ApiResults.created("/api/users/" + id, Map.of("userId", id)),
                    ApiResults::problem);
        }
    }
}
