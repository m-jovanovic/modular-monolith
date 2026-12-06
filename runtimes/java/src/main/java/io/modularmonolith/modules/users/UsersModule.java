package io.modularmonolith.modules.users;

import io.modularmonolith.common.application.ICacheService;
import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.IDomainEventHandler;
import io.modularmonolith.common.application.IEventBus;
import io.modularmonolith.common.application.IPermissionService;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.infrastructure.Argon2idPasswordHasher;
import io.modularmonolith.common.infrastructure.AppJwtCodec;
import io.modularmonolith.modules.users.database.UserRepository;
import io.modularmonolith.modules.users.database.UsersDb;
import io.modularmonolith.modules.users.features.ChangeUserRole.ChangeUserRoleCommand;
import io.modularmonolith.modules.users.features.ChangeUserRole.ChangeUserRoleCommandHandler;
import io.modularmonolith.modules.users.features.GetUser.GetUserQuery;
import io.modularmonolith.modules.users.features.GetUser.GetUserQueryHandler;
import io.modularmonolith.modules.users.features.GetUser.UserResponse;
import io.modularmonolith.modules.users.features.GetUserPermissions.GetUserPermissionsQuery;
import io.modularmonolith.modules.users.features.GetUserPermissions.GetUserPermissionsQueryHandler;
import io.modularmonolith.modules.users.features.GetUsers.GetUsersQuery;
import io.modularmonolith.modules.users.features.GetUsers.GetUsersQueryHandler;
import io.modularmonolith.modules.users.features.LoginUser.AuthTokenResponse;
import io.modularmonolith.modules.users.features.LoginUser.LoginUserCommand;
import io.modularmonolith.modules.users.features.LoginUser.LoginUserCommandHandler;
import io.modularmonolith.modules.users.features.ProvisionExternalUser.ProvisionExternalUserCommand;
import io.modularmonolith.modules.users.features.ProvisionExternalUser.ProvisionExternalUserCommandHandler;
import io.modularmonolith.modules.users.features.RegisterUser.RegisterUserCommand;
import io.modularmonolith.modules.users.features.RegisterUser.RegisterUserCommandHandler;
import io.modularmonolith.modules.users.features.RegisterUser.UserRegisteredDomainEventHandler;
import io.modularmonolith.modules.users.features.UpdateUserProfile.UpdateUserProfileCommand;
import io.modularmonolith.modules.users.features.UpdateUserProfile.UpdateUserProfileCommandHandler;
import io.modularmonolith.modules.users.features.UpdateUserProfile.UserProfileUpdatedDomainEventHandler;
import java.util.List;
import java.util.UUID;

public final class UsersModule implements IPermissionService {
    private final UserRepository readQueries;
    private final RegisterUserCommandHandler registerHandler;
    private final ProvisionExternalUserCommandHandler provisionExternalHandler;
    private final LoginUserCommandHandler loginHandler;
    private final UpdateUserProfileCommandHandler updateProfileHandler;
    private final ChangeUserRoleCommandHandler changeRoleHandler;
    private final GetUserQueryHandler getUserHandler;
    private final GetUsersQueryHandler getUsersHandler;
    private final GetUserPermissionsQueryHandler getUserPermissionsHandler;
    private final List<IDomainEventHandler<?>> domainEventHandlers;

    public UsersModule(
            UserRepository userRepo,
            UserRepository readQueries,
            Argon2idPasswordHasher hasher,
            AppJwtCodec jwtProvider,
            ICacheService cache,
            IDateTimeProvider clock,
            UsersDb uow,
            IEventBus eventBus) {
        this.readQueries = readQueries;
        this.registerHandler = new RegisterUserCommandHandler(userRepo, hasher, clock, uow);
        this.provisionExternalHandler = new ProvisionExternalUserCommandHandler(userRepo, clock, uow);
        this.loginHandler = new LoginUserCommandHandler(userRepo, readQueries, hasher, jwtProvider, uow);
        this.updateProfileHandler = new UpdateUserProfileCommandHandler(userRepo, clock, uow);
        this.changeRoleHandler = new ChangeUserRoleCommandHandler(userRepo, cache, uow);
        this.getUserHandler = new GetUserQueryHandler(readQueries);
        this.getUsersHandler = new GetUsersQueryHandler(readQueries);
        this.getUserPermissionsHandler = new GetUserPermissionsQueryHandler(readQueries);
        this.domainEventHandlers = List.of(
                new UserRegisteredDomainEventHandler(this.getUserHandler, eventBus),
                new UserProfileUpdatedDomainEventHandler(eventBus));
    }

    public boolean isOidcAuthMode() {
        return readQueries.isOidcAuthMode();
    }

    public Result<UUID> register(RegisterUserCommand cmd) {
        return registerHandler.handle(cmd);
    }

    public Result<UUID> provisionExternal(ProvisionExternalUserCommand cmd) {
        return provisionExternalHandler.handle(cmd);
    }

    public Result<AuthTokenResponse> authenticateLocal(LoginUserCommand cmd) {
        return loginHandler.handle(cmd);
    }

    public Result<Void> updateProfile(UpdateUserProfileCommand cmd) {
        return updateProfileHandler.handle(cmd);
    }

    public Result<Void> changeRole(ChangeUserRoleCommand cmd) {
        return changeRoleHandler.handle(cmd);
    }

    public Result<UserResponse> getUserById(UUID userId) {
        return getUserHandler.handle(new GetUserQuery(userId));
    }

    public Result<List<UserResponse>> getAllUsers() {
        return getUsersHandler.handle(new GetUsersQuery());
    }

    @Override
    public Result<PermissionsResponse> getUserPermissions(String identityId) {
        return getUserPermissionsHandler.handle(new GetUserPermissionsQuery(identityId));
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
        return domainEventHandlers;
    }

    public ChangeUserRoleCommandHandler changeRoleHandler() {
        return changeRoleHandler;
    }

    public GetUserQueryHandler getUserHandler() {
        return getUserHandler;
    }

    public GetUsersQueryHandler getUsersHandler() {
        return getUsersHandler;
    }

    public LoginUserCommandHandler loginHandler() {
        return loginHandler;
    }

    public UserRepository readQueries() {
        return readQueries;
    }

    public RegisterUserCommandHandler registerHandler() {
        return registerHandler;
    }

    public UpdateUserProfileCommandHandler updateProfileHandler() {
        return updateProfileHandler;
    }

    /** Registers a demo persona; the host calls this when demo data is enabled. */
    public Result<UUID> registerDemoUser(String email, String password, String firstName, String lastName, String role) {
        return register(new RegisterUserCommand(email, password, firstName, lastName, role));
    }
}
