package features

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/database"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

// changeAccess applies a change of a user's role or status and drops the user's cached permissions. A change that
// takes administration away is refused for the last active administrator. The user's row stays locked until
// commit, so a concurrent profile update cannot interleave, and change writes only what it changed.
func changeAccess(
	ctx context.Context,
	db *database.DB,
	cache *auth.Cache,
	userID uuid.UUID,
	losesAdmin bool,
	change func(txCtx context.Context, user *usersdomain.User) error,
) (domain.Result[struct{}], error) {
	var user *usersdomain.User
	var lastAdministrator bool
	err := db.ExecuteInTx(ctx, func(txCtx context.Context) error {
		otherAdministrators, err := db.LockOtherAdministrators(txCtx, userID)
		if err != nil {
			return err
		}
		if user, err = db.GetByID(txCtx, userID); err != nil || user == nil {
			return err
		}
		if losesAdmin && user.IsActiveAdministrator() && !otherAdministrators {
			lastAdministrator = true
			return nil
		}
		return change(txCtx, user)
	})
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if user == nil {
		return domain.FailureUnit(usersdomain.ErrUserNotFound(userID)), nil
	}
	if lastAdministrator {
		return domain.FailureUnit(usersdomain.ErrLastAdministrator), nil
	}

	cache.Remove("auth:permissions:" + user.IdentityID)
	return domain.SuccessUnit(), nil
}
