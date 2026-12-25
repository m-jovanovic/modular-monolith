// Package users is the Users module: accounts, credentials, JWT issuance and RBAC permissions.
package users

import (
	"context"
	"fmt"
	"log/slog"
	"strings"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/outbox"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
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
	Outbox            *outbox.Processor
	PermissionService *features.PermissionService

	authMode          string
	registerUser      *features.RegisterUserHandler
	createFirstAdmin  *features.CreateFirstAdminHandler
	loginUser         *features.LoginUserHandler
	getUser           *features.GetUserHandler
	getUsers          *features.GetUsersHandler
	updateUserProfile *features.UpdateUserProfileHandler
	changeUserRole    *features.ChangeUserRoleHandler
	changeUserStatus  *features.ChangeUserStatusHandler
}

// New wires the users handlers and builds its outbox processor.
func New(
	pool *pgxpool.Pool,
	authMode string,
	hasher *auth.Argon2idPasswordHasher,
	jwtMgr *auth.JWTManager,
	clock common.Clock,
	cache *auth.Cache,
	eventBus eventbus.Bus,
	tracer *common.Telemetry,
	outboxOpts outbox.Options,
) *Module {
	signal := outbox.NewSignal()
	db := database.NewDB(pool, signal)
	getUser := features.NewGetUserHandler(pool)
	registerUser := features.NewRegisterUserHandler(db, hasher, clock)

	domainEventHandlers := map[string][]outbox.Handler{
		usersdomain.EventTypeUserRegistered: {
			outbox.On("UserRegisteredDomainEventHandler", features.NewUserRegisteredDomainEventHandler(getUser, eventBus).Handle),
		},
		usersdomain.EventTypeUserProfileUpdated: {
			outbox.On("UserProfileUpdatedDomainEventHandler", features.NewUserProfileUpdatedDomainEventHandler(eventBus).Handle),
		},
	}

	return &Module{
		Outbox: outbox.NewProcessor("Users", database.SchemaName, pool, signal, domainEventHandlers, tracer, outboxOpts),
		PermissionService: features.NewPermissionService(
			pool,
			features.NewProvisionExternalUserHandler(db, clock),
			db,
		),
		authMode:          authMode,
		registerUser:      registerUser,
		createFirstAdmin:  features.NewCreateFirstAdminHandler(db, registerUser, hasher),
		loginUser:         features.NewLoginUserHandler(db, pool, hasher, jwtMgr),
		getUser:           getUser,
		getUsers:          features.NewGetUsersHandler(pool),
		updateUserProfile: features.NewUpdateUserProfileHandler(db, clock),
		changeUserRole:    features.NewChangeUserRoleHandler(db, cache),
		changeUserStatus:  features.NewChangeUserStatusHandler(db, cache),
	}
}

func (m *Module) MapEndpoints(mux *web.Router, guard *auth.Guard, authLimiter *web.RateLimiter) {
	mux.Handle("POST /api/users/register", authLimiter.Limit(features.RegisterUserEndpoint(m.registerUser, m.authMode)))
	mux.Handle("POST /api/users/login", authLimiter.Limit(features.LoginUserEndpoint(m.loginUser, m.authMode)))
	mux.Handle("GET /api/users/me", guard.RequirePermission(features.PermUsersRead, features.GetCurrentUserEndpoint(m.getUser)))
	mux.Handle("GET /api/users", guard.RequirePermission(features.PermUsersModify, features.GetUsersEndpoint(m.getUsers)))
	mux.Handle("PUT /api/users/me/profile", guard.RequirePermission(features.PermUsersRead, features.UpdateUserProfileEndpoint(m.updateUserProfile)))
	mux.Handle("PUT /api/users/{id}/role", guard.RequirePermission(features.PermUsersModify, features.ChangeUserRoleEndpoint(m.changeUserRole)))
	mux.Handle("PUT /api/users/{id}/status", guard.RequirePermission(features.PermUsersModify, features.ChangeUserStatusEndpoint(m.changeUserStatus)))
}

// EnsureFirstAdmin gives the configured account the Admin role while there is no administrator. A refusal is
// logged and does not stop the host, which would otherwise be unreachable over one setting.
func (m *Module) EnsureFirstAdmin(ctx context.Context, email, password string) error {
	res, err := m.createFirstAdmin.Handle(ctx, features.CreateFirstAdminCommand{Email: email, Password: password})
	switch {
	case err != nil:
		return err
	case res.IsFailure():
		reasons := []string{res.Error().Error()}
		for _, rule := range res.Error().ValidationErrors {
			reasons = append(reasons, rule.Code)
		}
		slog.Error("the first administrator was not created", "error", strings.Join(reasons, ", "))
	case res.Value():
		slog.Info("created the first administrator; FirstAdmin__Password can now be removed from the configuration")
	}
	return nil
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
		role, ok := usersdomain.RoleFromName(u.Role)
		if !ok {
			return fmt.Errorf("demo user %s has unknown role %q", u.Email, u.Role)
		}
		res, err := m.registerUser.HandleWithRole(ctx, features.RegisterUserCommand{
			Email:     u.Email,
			Password:  u.Password,
			FirstName: u.FirstName,
			LastName:  u.LastName,
		}, role)
		if err != nil {
			return err
		}
		if res.IsFailure() && res.Error().Code != usersdomain.ErrEmailAlreadyInUse.Code {
			return fmt.Errorf("demo user %s was not created: %w", u.Email, res.Error())
		}
	}
	return nil
}
