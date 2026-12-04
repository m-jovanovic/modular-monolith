package io.orbit.modules.users.application;

import io.orbit.common.application.ICacheService;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.common.application.IPermissionService;
import io.orbit.common.application.OrbitException;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.DomainError;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.users.application.UsersContracts.AuthTokenResponse;
import io.orbit.modules.users.application.UsersContracts.ChangeUserRoleCommand;
import io.orbit.modules.users.application.UsersContracts.IUsersReadQueries;
import io.orbit.modules.users.application.UsersContracts.LoginUserCommand;
import io.orbit.modules.users.application.UsersContracts.ProvisionExternalUserCommand;
import io.orbit.modules.users.application.UsersContracts.RegisterUserCommand;
import io.orbit.modules.users.application.UsersContracts.UpdateUserProfileCommand;
import io.orbit.modules.users.application.UsersContracts.UserResponse;
import io.orbit.modules.users.domain.IUsersDomainPorts.IJwtProvider;
import io.orbit.modules.users.domain.IUsersDomainPorts.IPasswordHasher;
import io.orbit.modules.users.domain.IUsersDomainPorts.IUserRepository;
import io.orbit.modules.users.domain.IUsersDomainPorts.IUsersUnitOfWork;
import io.orbit.modules.users.domain.Role;
import io.orbit.modules.users.domain.User;
import io.orbit.modules.users.domain.UserErrors;
import io.orbit.modules.users.domain.UserProfileUpdatedDomainEvent;
import io.orbit.modules.users.domain.UserRegisteredDomainEvent;
import io.orbit.modules.users.integrationevents.UserProfileUpdatedIntegrationEvent;
import io.orbit.modules.users.integrationevents.UserRegisteredIntegrationEvent;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

public final class UsersApplicationFacade implements IPermissionService {
    private final IUserRepository userRepo;
    private final IUsersReadQueries readQueries;
    private final IPasswordHasher hasher;
    private final IJwtProvider jwtProvider;
    private final ICacheService cache;
    private final IDateTimeProvider clock;
    private final IUsersUnitOfWork uow;
    private final IEventBus eventBus;

    public UsersApplicationFacade(
            IUserRepository userRepo,
            IUsersReadQueries readQueries,
            IPasswordHasher hasher,
            IJwtProvider jwtProvider,
            ICacheService cache,
            IDateTimeProvider clock,
            IUsersUnitOfWork uow,
            IEventBus eventBus) {
        this.userRepo = userRepo;
        this.readQueries = readQueries;
        this.hasher = hasher;
        this.jwtProvider = jwtProvider;
        this.cache = cache;
        this.clock = clock;
        this.uow = uow;
        this.eventBus = eventBus;
    }

    public boolean isOidcAuthMode() {
        return readQueries.isOidcAuthMode();
    }

    public Result<UUID> register(RegisterUserCommand cmd) {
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

    public Result<UUID> provisionExternal(ProvisionExternalUserCommand cmd) {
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

    public Result<AuthTokenResponse> authenticateLocal(LoginUserCommand cmd) {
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

    public Result<Void> updateProfile(UpdateUserProfileCommand cmd) {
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

    public Result<Void> changeRole(ChangeUserRoleCommand cmd) {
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

    public Result<UserResponse> getUserById(UUID userId) {
        return readQueries.findUserById(userId)
                .map(Result::success)
                .orElseGet(() -> Result.failure(UserErrors.notFound(userId)));
    }

    public Result<List<UserResponse>> getAllUsers() {
        return Result.success(readQueries.findAllUsers());
    }

    @Override
    public Result<PermissionsResponse> getUserPermissions(String identityId) {
        return readQueries.findActivePermissions(identityId)
                .map(Result::success)
                .orElseGet(() -> Result.failure(DomainError.notFound(
                        "Users.PermissionsNotFound",
                        "No active permissions found for identity '" + identityId + "'.")));
    }

    @Override
    public Result<PermissionsResponse> getOrProvisionExternalUser(ExternalIdentityInfo externalIdentity) {
        Result<UUID> provisioned = provisionExternal(new ProvisionExternalUserCommand(
                externalIdentity.identityId(),
                externalIdentity.email(),
                externalIdentity.firstName(),
                externalIdentity.lastName()));
        if (provisioned.isFailure()) {
            return Result.failure(provisioned.error());
        }
        return getUserPermissions(externalIdentity.identityId());
    }

    public List<IDomainEventHandler<?>> domainEventHandlers() {
        IDomainEventHandler<UserRegisteredDomainEvent> onRegistered = new IDomainEventHandler<>() {
            @Override
            public Class<UserRegisteredDomainEvent> eventType() {
                return UserRegisteredDomainEvent.class;
            }

            @Override
            public void handle(UserRegisteredDomainEvent ev) {
                Result<UserResponse> loaded = getUserById(ev.userId());
                if (loaded.isFailure()) {
                    throw new OrbitException("GetUserQuery", loaded.error());
                }
                UserResponse u = loaded.value();
                eventBus.publish(new UserRegisteredIntegrationEvent(
                        ev.id(), ev.occurredOnUtc(), u.id(), u.email(), u.firstName(), u.lastName()));
            }
        };

        IDomainEventHandler<UserProfileUpdatedDomainEvent> onProfileUpdated = new IDomainEventHandler<>() {
            @Override
            public Class<UserProfileUpdatedDomainEvent> eventType() {
                return UserProfileUpdatedDomainEvent.class;
            }

            @Override
            public void handle(UserProfileUpdatedDomainEvent ev) {
                eventBus.publish(new UserProfileUpdatedIntegrationEvent(
                        ev.id(), ev.occurredOnUtc(), ev.userId(), ev.firstName(), ev.lastName()));
            }
        };

        return List.of(onRegistered, onProfileUpdated);
    }
}
