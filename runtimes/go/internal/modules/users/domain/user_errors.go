package domain

import (
	"fmt"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

func ErrUserNotFound(id uuid.UUID) domain.Error {
	return domain.NewNotFound("Users.NotFound", fmt.Sprintf("The user with identifier '%s' was not found.", id))
}

var (
	ErrEmailAlreadyInUse  = domain.NewConflict("Users.EmailAlreadyInUse", "The specified email address is already registered.")
	ErrInvalidCredentials = domain.NewProblem("Users.InvalidCredentials", "Invalid email or password.")
	// ErrFirstAdminEmailTaken means somebody registered the configured email with another password.
	ErrFirstAdminEmailTaken = domain.NewConflict("Users.FirstAdminEmailTaken", "The first administrator's email is already registered with a different password or is deactivated.")
	// ErrLastAdministrator means the change would leave nobody who can manage users.
	ErrLastAdministrator = domain.NewConflict("Users.LastAdministrator", "At least one active administrator must remain.")
	ErrUserDeactivated   = domain.NewProblem("Users.Deactivated", "This user account has been deactivated.")
)

func ErrInvalidRole(roleName string) domain.Error {
	return domain.NewProblem("Users.InvalidRole", fmt.Sprintf("The role '%s' is not recognized.", roleName))
}
