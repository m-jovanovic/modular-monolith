// Package users is the Users module: accounts, credentials, JWT issuance and RBAC permissions.
package users

import (
	"context"
	"net/http"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/database"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/features"
)

const SchemaName = database.SchemaName

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	return database.Migrate(ctx, pool)
}

// Module holds the users use case handlers, the permission service used by the HTTP guard and the outbox processor.
type Module struct {
	Outbox            *infrastructure.OutboxProcessor
	PermissionService *features.PermissionService

	authMode          string
	registerUser      *features.RegisterUserHandler
	loginUser         *features.LoginUserHandler
	getUser           *features.GetUserHandler
	getUsers          *features.GetUsersHandler
	updateUserProfile *features.UpdateUserProfileHandler
	changeUserRole    *features.ChangeUserRoleHandler
}

// New wires the users handlers and builds its outbox processor.
func New(
	pool *pgxpool.Pool,
	authMode string,
	hasher *infrastructure.Argon2idPasswordHasher,
	jwtMgr *infrastructure.JWTManager,
	clock application.Clock,
	cache *application.Cache,
	eventBus application.EventBus,
	tracer application.SpanRecorder,
) *Module {
	signal := infrastructure.NewOutboxSignal()
	db := database.NewDB(pool, signal)
	getUser := features.NewGetUserHandler(pool)

	domainEventHandlers := map[string][]infrastructure.DomainEventDispatcher{
		usersdomain.EventTypeUserRegistered: {
			infrastructure.DomainEventHandler("UserRegisteredDomainEventHandler", features.NewUserRegisteredDomainEventHandler(getUser, eventBus).Handle),
		},
		usersdomain.EventTypeUserProfileUpdated: {
			infrastructure.DomainEventHandler("UserProfileUpdatedDomainEventHandler", features.NewUserProfileUpdatedDomainEventHandler(eventBus).Handle),
		},
	}

	return &Module{
		Outbox: infrastructure.NewOutboxProcessor("Users", pool, database.OutboxQueries, signal, domainEventHandlers, tracer),
		PermissionService: features.NewPermissionService(
			features.NewGetUserPermissionsHandler(pool),
			features.NewProvisionExternalUserHandler(db, clock),
		),
		authMode:          authMode,
		registerUser:      features.NewRegisterUserHandler(db, hasher, clock),
		loginUser:         features.NewLoginUserHandler(db, pool, hasher, jwtMgr),
		getUser:           getUser,
		getUsers:          features.NewGetUsersHandler(pool),
		updateUserProfile: features.NewUpdateUserProfileHandler(db, clock),
		changeUserRole:    features.NewChangeUserRoleHandler(db, cache),
	}
}

// MapEndpoints registers the users HTTP endpoints.
func (m *Module) MapEndpoints(mux *http.ServeMux, guard *presentation.Guard) {
	mux.HandleFunc("POST /api/users/register", features.RegisterUserEndpoint(m.registerUser, m.authMode))
	mux.HandleFunc("POST /api/users/login", features.LoginUserEndpoint(m.loginUser, m.authMode))
	mux.HandleFunc("GET /api/users/me", guard.RequirePermission(features.PermUsersRead, features.GetCurrentUserEndpoint(m.getUser)))
	mux.HandleFunc("GET /api/users", guard.RequirePermission(features.PermUsersModify, features.GetUsersEndpoint(m.getUsers)))
	mux.HandleFunc("PUT /api/users/me/profile", guard.RequirePermission(features.PermUsersRead, features.UpdateUserProfileEndpoint(m.updateUserProfile)))
	mux.HandleFunc("PUT /api/users/{id}/role", guard.RequirePermission(features.PermUsersModify, features.ChangeUserRoleEndpoint(m.changeUserRole)))
}

// DemoUser is a demo account created at startup when demo seeding is enabled.
type DemoUser struct {
	Email     string
	Password  string
	FirstName string
	LastName  string
	Role      string
}

// SeedDemoUsers registers the demo accounts. Accounts that already exist are left unchanged.
func (m *Module) SeedDemoUsers(ctx context.Context, demoUsers []DemoUser) error {
	for _, u := range demoUsers {
		_, err := m.registerUser.Handle(ctx, features.RegisterUserCommand{
			Email:     u.Email,
			Password:  u.Password,
			FirstName: u.FirstName,
			LastName:  u.LastName,
			RoleName:  u.Role,
		})
		if err != nil {
			return err
		}
	}
	return nil
}
