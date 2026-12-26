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

	return changeAccess(ctx, h.db, h.cache, cmd.UserID, !*cmd.IsActive, func(txCtx context.Context, user *usersdomain.User) error {
		user.IsActive = *cmd.IsActive
		return h.db.UpdateStatus(txCtx, user)
	})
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
		web.WriteNoContent(w, res, err)
	}
}
