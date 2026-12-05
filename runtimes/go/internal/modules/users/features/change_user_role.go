package features

import (
	"context"
	"net/http"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/database"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

type ChangeUserRoleCommand struct {
	UserID   uuid.UUID
	RoleName string
}

type ChangeUserRoleHandler struct {
	db    *database.DB
	cache *application.Cache
}

func NewChangeUserRoleHandler(db *database.DB, cache *application.Cache) *ChangeUserRoleHandler {
	return &ChangeUserRoleHandler{db: db, cache: cache}
}

func (h *ChangeUserRoleHandler) Handle(ctx context.Context, cmd ChangeUserRoleCommand) (domain.Result[struct{}], error) {
	var verrs []domain.Error
	if cmd.UserID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("UserId.Invalid", "UserId is required."))
	}
	if strings.TrimSpace(cmd.RoleName) == "" || len(strings.TrimSpace(cmd.RoleName)) > 50 {
		verrs = append(verrs, domain.NewValidationFieldError("RoleName.Invalid", "RoleName is required and must not exceed 50 characters."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	role, ok := usersdomain.RoleFromName(cmd.RoleName)
	if !ok {
		return domain.FailureUnit(usersdomain.ErrInvalidRole(cmd.RoleName)), nil
	}

	user, err := h.db.GetByID(ctx, cmd.UserID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if user == nil {
		return domain.FailureUnit(usersdomain.ErrUserNotFound(cmd.UserID)), nil
	}

	user.SetSingleRole(role)
	if err := h.db.SaveUser(ctx, user); err != nil {
		return domain.Result[struct{}]{}, err
	}

	h.cache.Remove("auth:permissions:" + user.IdentityID)
	return domain.SuccessUnit(), nil
}

type changeRoleRequest struct {
	RoleName string `json:"roleName"`
}

func ChangeUserRoleEndpoint(h *ChangeUserRoleHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := presentation.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}

		var req changeRoleRequest
		if verr, ok := presentation.DecodeJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}

		res, err := h.Handle(r.Context(), ChangeUserRoleCommand{
			UserID:   id,
			RoleName: req.RoleName,
		})
		if err != nil {
			presentation.WriteUnexpectedError(w, err)
			return
		}
		if res.IsFailure() {
			presentation.WriteProblem(w, res.Error())
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}
}
