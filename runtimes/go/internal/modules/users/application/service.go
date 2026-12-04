package application

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/abstractions"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/authentication/loginuser"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/authentication/provisionexternaluser"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/authentication/registeruser"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/users/changeuserrole"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/users/getuser"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/users/getuserpermissions"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/users/getusers"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/users/updateuserprofile"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

type (
	Store                        = abstractions.Store
	UserResponse                 = getuser.UserResponse
	AuthTokenResponse            = loginuser.AuthTokenResponse
	RegisterUserCommand          = registeruser.Command
	ProvisionExternalUserCommand = provisionexternaluser.Command
	LoginUserCommand             = loginuser.Command
	UpdateUserProfileCommand     = updateuserprofile.Command
	ChangeUserRoleCommand        = changeuserrole.Command
	GetUserQuery                 = getuser.Query
	GetUsersQuery                = getusers.Query
	GetUserPermissionsQuery      = getuserpermissions.Query
)

type Service struct {
	registerUser              *registeruser.Handler
	userRegisteredEvtHandler  *registeruser.DomainEventHandler
	loginUser                 *loginuser.Handler
	provisionExternalUser     *provisionexternaluser.Handler
	getUser                   *getuser.Handler
	getUsers                  *getusers.Handler
	getUserPermissions        *getuserpermissions.Handler
	updateUserProfile         *updateuserprofile.Handler
	userProfileUpdatedHandler *updateuserprofile.DomainEventHandler
	changeUserRole            *changeuserrole.Handler
}

func NewService(
	store Store,
	passwordHasher usersdomain.PasswordHasher,
	jwtProvider usersdomain.JWTProvider,
	clock application.Clock,
	cache application.Cache,
	eventBus application.EventBus,
) *Service {
	getUserHandler := getuser.NewHandler(store)
	return &Service{
		registerUser:              registeruser.NewHandler(store, passwordHasher, clock),
		userRegisteredEvtHandler:  registeruser.NewDomainEventHandler(getUserHandler, eventBus),
		loginUser:                 loginuser.NewHandler(store, passwordHasher, jwtProvider),
		provisionExternalUser:     provisionexternaluser.NewHandler(store, clock),
		getUser:                   getUserHandler,
		getUsers:                  getusers.NewHandler(store),
		getUserPermissions:        getuserpermissions.NewHandler(store),
		updateUserProfile:         updateuserprofile.NewHandler(store, clock),
		userProfileUpdatedHandler: updateuserprofile.NewDomainEventHandler(eventBus),
		changeUserRole:            changeuserrole.NewHandler(store, cache),
	}
}

func (s *Service) RegisterUser(ctx context.Context, cmd RegisterUserCommand) (domain.Result[uuid.UUID], error) {
	return s.registerUser.Handle(ctx, cmd)
}

func (s *Service) ProvisionExternalUser(ctx context.Context, cmd ProvisionExternalUserCommand) (domain.Result[uuid.UUID], error) {
	return s.provisionExternalUser.Handle(ctx, cmd)
}

func (s *Service) LoginUser(ctx context.Context, cmd LoginUserCommand) (domain.Result[AuthTokenResponse], error) {
	return s.loginUser.Handle(ctx, cmd)
}

func (s *Service) UpdateUserProfile(ctx context.Context, cmd UpdateUserProfileCommand) (domain.Result[struct{}], error) {
	return s.updateUserProfile.Handle(ctx, cmd)
}

func (s *Service) ChangeUserRole(ctx context.Context, cmd ChangeUserRoleCommand) (domain.Result[struct{}], error) {
	return s.changeUserRole.Handle(ctx, cmd)
}

func (s *Service) GetUser(ctx context.Context, userID uuid.UUID) (domain.Result[UserResponse], error) {
	return s.getUser.Handle(ctx, getuser.Query{UserID: userID})
}

func (s *Service) GetUsers(ctx context.Context) (domain.Result[[]UserResponse], error) {
	return s.getUsers.Handle(ctx, getusers.Query{})
}

func (s *Service) GetUserPermissions(ctx context.Context, identityID string) (domain.Result[application.UserPermissions], error) {
	return s.getUserPermissions.Handle(ctx, getuserpermissions.Query{IdentityID: identityID})
}

func (s *Service) HandleUserRegisteredDomainEvent(ctx context.Context, evt usersdomain.UserRegisteredDomainEvent) error {
	return s.userRegisteredEvtHandler.Handle(ctx, evt)
}

func (s *Service) HandleUserProfileUpdatedDomainEvent(ctx context.Context, evt usersdomain.UserProfileUpdatedDomainEvent) error {
	return s.userProfileUpdatedHandler.Handle(ctx, evt)
}
