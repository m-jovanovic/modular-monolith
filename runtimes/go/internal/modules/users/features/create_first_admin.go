package features

import (
	"context"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/database"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

// CreateFirstAdminCommand carries the operator's configuration. No endpoint sends it.
type CreateFirstAdminCommand struct {
	Email    string
	Password string
}

// CreateFirstAdminHandler gives a new installation its first administrator. It does nothing once any active user
// has the Admin role, so the configuration can stay in place.
type CreateFirstAdminHandler struct {
	db             *database.DB
	registerUser   *RegisterUserHandler
	passwordHasher *auth.Argon2idPasswordHasher
}

func NewCreateFirstAdminHandler(db *database.DB, registerUser *RegisterUserHandler, passwordHasher *auth.Argon2idPasswordHasher) *CreateFirstAdminHandler {
	return &CreateFirstAdminHandler{db: db, registerUser: registerUser, passwordHasher: passwordHasher}
}

// Handle returns true when it created or promoted the administrator, and false when there already is one.
func (h *CreateFirstAdminHandler) Handle(ctx context.Context, cmd CreateFirstAdminCommand) (domain.Result[bool], error) {
	exists, err := h.db.AdminExists(ctx)
	if err != nil {
		return domain.Result[bool]{}, err
	}
	if exists {
		return domain.Success(false), nil
	}

	registered, err := h.registerUser.HandleWithRole(ctx, RegisterUserCommand{
		Email:     cmd.Email,
		Password:  cmd.Password,
		FirstName: "First",
		LastName:  "Administrator",
	}, usersdomain.RoleAdmin)
	if err != nil {
		return domain.Result[bool]{}, err
	}
	if registered.IsSuccess() {
		return domain.Success(true), nil
	}
	if registered.Error().Code != usersdomain.ErrEmailAlreadyInUse.Code {
		return domain.Failure[bool](registered.Error()), nil
	}

	// Registration is open and emails are not verified, so the email alone proves nothing. Only an account that
	// also has the configured password belongs to the operator.
	user, err := h.db.GetByEmail(ctx, strings.ToLower(strings.TrimSpace(cmd.Email)))
	if err != nil {
		return domain.Result[bool]{}, err
	}
	if user == nil || !user.IsActive || user.PasswordHash == nil {
		return domain.Failure[bool](usersdomain.ErrFirstAdminEmailTaken), nil
	}
	verified, err := h.passwordHasher.Verify(ctx, cmd.Password, *user.PasswordHash)
	if err != nil {
		return domain.Result[bool]{}, err
	}
	if !verified {
		return domain.Failure[bool](usersdomain.ErrFirstAdminEmailTaken), nil
	}
	promoted, err := promoteToAdmin(ctx, h.db, user.ID)
	if err != nil {
		return domain.Result[bool]{}, err
	}
	if !promoted {
		return domain.Failure[bool](usersdomain.ErrFirstAdminEmailTaken), nil
	}
	return domain.Success(true), nil
}

// promoteToAdmin replaces an active user's roles with Admin. The row stays locked until commit.
func promoteToAdmin(ctx context.Context, db *database.DB, userID uuid.UUID) (bool, error) {
	promoted := false
	err := db.ExecuteInTx(ctx, func(txCtx context.Context) error {
		user, err := db.GetByID(txCtx, userID)
		if err != nil || user == nil || !user.IsActive {
			return err
		}
		user.SetSingleRole(usersdomain.RoleAdmin)
		promoted = true
		return db.ReplaceRoles(txCtx, user)
	})
	return promoted && err == nil, err
}
