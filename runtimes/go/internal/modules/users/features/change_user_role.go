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

type ChangeUserRoleCommand struct {
	UserID   uuid.UUID
	RoleName string
}

type ChangeUserRoleHandler struct {
	db    *database.DB
	cache *auth.Cache
}

func NewChangeUserRoleHandler(db *database.DB, cache *auth.Cache) *ChangeUserRoleHandler {
	return &ChangeUserRoleHandler{db: db, cache: cache}
}

func (h *ChangeUserRoleHandler) Handle(ctx context.Context, cmd ChangeUserRoleCommand) (domain.Result[struct{}], error) {
	v := domain.NewValidator()
	v.NotEmptyUUID("UserId", cmd.UserID)
	v.NotEmpty("RoleName", cmd.RoleName).MaxLength("RoleName", cmd.RoleName, 50)
	if verr, failed := v.Err(); failed {
		return domain.FailureUnit(verr), nil
	}

	role, ok := usersdomain.RoleFromName(cmd.RoleName)
	if !ok {
		return domain.FailureUnit(usersdomain.ErrInvalidRole(cmd.RoleName)), nil
	}

	return changeAccess(ctx, h.db, h.cache, cmd.UserID, role != usersdomain.RoleAdmin, func(txCtx context.Context, user *usersdomain.User) error {
		user.SetSingleRole(role)
		return h.db.ReplaceRoles(txCtx, user)
	})
}

type changeRoleRequest struct {
	RoleName string `json:"roleName"`
}

func ChangeUserRoleEndpoint(h *ChangeUserRoleHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := web.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}

		var req changeRoleRequest
		if verr, ok := web.DecodeJSON(r, &req); !ok {
			web.WriteProblem(w, verr)
			return
		}

		res, err := h.Handle(r.Context(), ChangeUserRoleCommand{
			UserID:   id,
			RoleName: req.RoleName,
		})
		web.WriteNoContent(w, res, err)
	}
}
