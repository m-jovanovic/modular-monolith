package features

import (
	"context"
	"net/http"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/database"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

type ChangeUserStatusCommand struct {
	UserID   uuid.UUID
	IsActive *bool
}

// ChangeUserStatusHandler deactivates a user, who can then neither sign in nor use a token they already have, or
// activates them again.
type ChangeUserStatusHandler struct {
	db    *database.DB
	cache *auth.Cache
}

func NewChangeUserStatusHandler(db *database.DB, cache *auth.Cache) *ChangeUserStatusHandler {
	return &ChangeUserStatusHandler{db: db, cache: cache}
}

func (h *ChangeUserStatusHandler) Handle(ctx context.Context, cmd ChangeUserStatusCommand) (domain.Result[struct{}], error) {
	v := domain.NewValidator()
	v.NotEmptyUUID("UserId", cmd.UserID)
	v.Rule("IsActive", domain.RuleNotEmpty, cmd.IsActive != nil, "'IsActive' must not be empty.")
	if verr, failed := v.Err(); failed {
		return domain.FailureUnit(verr), nil
	}

	// The user's row stays locked until commit, so a concurrent profile update cannot interleave, and only the
	// status is written.
	var user *usersdomain.User
	var lastAdministrator bool
	err := h.db.ExecuteInTx(ctx, func(txCtx context.Context) error {
		otherAdministrators, err := h.db.LockOtherAdministrators(txCtx, cmd.UserID)
		if err != nil {
			return err
		}
		if user, err = h.db.GetByID(txCtx, cmd.UserID); err != nil || user == nil {
			return err
		}
		if !*cmd.IsActive && user.IsActiveAdministrator() && !otherAdministrators {
			lastAdministrator = true
			return nil
		}
		user.IsActive = *cmd.IsActive
		return h.db.UpdateStatus(txCtx, user)
	})
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if user == nil {
		return domain.FailureUnit(usersdomain.ErrUserNotFound(cmd.UserID)), nil
	}
	if lastAdministrator {
		return domain.FailureUnit(usersdomain.ErrLastAdministrator), nil
	}

	h.cache.Remove("auth:permissions:" + user.IdentityID)
	return domain.SuccessUnit(), nil
}

type changeStatusRequest struct {
	IsActive *bool `json:"isActive"`
}

func ChangeUserStatusEndpoint(h *ChangeUserStatusHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := web.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}

		var req changeStatusRequest
		if verr, ok := web.DecodeJSON(r, &req); !ok {
			web.WriteProblem(w, verr)
			return
		}

		res, err := h.Handle(r.Context(), ChangeUserStatusCommand{
			UserID:   id,
			IsActive: req.IsActive,
		})
		if err != nil {
			web.WriteUnexpectedError(w, err)
			return
		}
		if res.IsFailure() {
			web.WriteProblem(w, res.Error())
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}
}
