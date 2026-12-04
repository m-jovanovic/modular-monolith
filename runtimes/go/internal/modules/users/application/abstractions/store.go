package abstractions

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/users/getuser"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

type UserResponse = getuser.UserResponse
type PasswordHasher = usersdomain.PasswordHasher
type JWTProvider = usersdomain.JWTProvider

// Store abstracts transactional write persistence + read projections in the users schema.
type Store interface {
	ExistsByEmail(ctx context.Context, email string) (bool, error)
	GetByID(ctx context.Context, id uuid.UUID) (*usersdomain.User, error)
	GetByEmail(ctx context.Context, email string) (*usersdomain.User, error)
	GetByIdentityID(ctx context.Context, identityID string) (*usersdomain.User, error)
	InsertUser(ctx context.Context, user *usersdomain.User) error
	SaveUser(ctx context.Context, user *usersdomain.User) error

	QueryUserByID(ctx context.Context, id uuid.UUID) (*UserResponse, error)
	QueryAllUsers(ctx context.Context) ([]UserResponse, error)
	QueryUserPermissions(ctx context.Context, identityID string) (application.UserPermissions, bool, error)
}
