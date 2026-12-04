package io.orbit.modules.users.application;

import io.orbit.common.application.ICacheService;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.common.application.IPermissionService;
import io.orbit.common.domain.Result;
import io.orbit.modules.users.application.abstractions.IUsersReadQueries;
import io.orbit.modules.users.application.authentication.loginuser.AuthTokenResponse;
import io.orbit.modules.users.application.authentication.loginuser.LoginUserCommand;
import io.orbit.modules.users.application.authentication.loginuser.LoginUserCommandHandler;
import io.orbit.modules.users.application.authentication.provisionexternaluser.ProvisionExternalUserCommand;
import io.orbit.modules.users.application.authentication.provisionexternaluser.ProvisionExternalUserCommandHandler;
import io.orbit.modules.users.application.authentication.registeruser.RegisterUserCommand;
import io.orbit.modules.users.application.authentication.registeruser.RegisterUserCommandHandler;
import io.orbit.modules.users.application.authentication.registeruser.UserRegisteredDomainEventHandler;
import io.orbit.modules.users.application.users.changeuserrole.ChangeUserRoleCommand;
import io.orbit.modules.users.application.users.changeuserrole.ChangeUserRoleCommandHandler;
import io.orbit.modules.users.application.users.getuser.GetUserQuery;
import io.orbit.modules.users.application.users.getuser.GetUserQueryHandler;
import io.orbit.modules.users.application.users.getuser.UserResponse;
import io.orbit.modules.users.application.users.getuserpermissions.GetUserPermissionsQuery;
import io.orbit.modules.users.application.users.getuserpermissions.GetUserPermissionsQueryHandler;
import io.orbit.modules.users.application.users.getusers.GetUsersQuery;
import io.orbit.modules.users.application.users.getusers.GetUsersQueryHandler;
import io.orbit.modules.users.application.users.updateuserprofile.UpdateUserProfileCommand;
import io.orbit.modules.users.application.users.updateuserprofile.UpdateUserProfileCommandHandler;
import io.orbit.modules.users.application.users.updateuserprofile.UserProfileUpdatedDomainEventHandler;
import io.orbit.modules.users.domain.abstractions.IJwtProvider;
import io.orbit.modules.users.domain.abstractions.IPasswordHasher;
import io.orbit.modules.users.domain.abstractions.IUsersUnitOfWork;
import io.orbit.modules.users.domain.users.IUserRepository;
import java.util.List;
import java.util.UUID;

public final class UsersApplicationFacade implements IPermissionService {
    private final IUsersReadQueries readQueries;
    private final RegisterUserCommandHandler registerHandler;
    private final ProvisionExternalUserCommandHandler provisionExternalHandler;
    private final LoginUserCommandHandler loginHandler;
    private final UpdateUserProfileCommandHandler updateProfileHandler;
    private final ChangeUserRoleCommandHandler changeRoleHandler;
    private final GetUserQueryHandler getUserHandler;
    private final GetUsersQueryHandler getUsersHandler;
    private final GetUserPermissionsQueryHandler getUserPermissionsHandler;
    private final List<IDomainEventHandler<?>> domainEventHandlers;

    public UsersApplicationFacade(
            IUserRepository userRepo,
            IUsersReadQueries readQueries,
            IPasswordHasher hasher,
            IJwtProvider jwtProvider,
            ICacheService cache,
            IDateTimeProvider clock,
            IUsersUnitOfWork uow,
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
}
