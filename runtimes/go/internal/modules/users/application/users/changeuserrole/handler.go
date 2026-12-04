package changeuserrole

import (
	"context"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/abstractions"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

type Handler struct {
	store abstractions.Store
	cache application.Cache
}

func NewHandler(store abstractions.Store, cache application.Cache) *Handler {
	return &Handler{store: store, cache: cache}
}

func (h *Handler) Handle(ctx context.Context, cmd Command) (domain.Result[struct{}], error) {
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

	user, err := h.store.GetByID(ctx, cmd.UserID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if user == nil {
		return domain.FailureUnit(usersdomain.ErrUserNotFound(cmd.UserID)), nil
	}

	user.SetSingleRole(role)
	if err := h.store.SaveUser(ctx, user); err != nil {
		return domain.Result[struct{}]{}, err
	}

	h.cache.Remove("auth:permissions:" + user.IdentityID)
	return domain.SuccessUnit(), nil
}
