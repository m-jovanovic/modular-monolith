package getuserpermissions

import (
	"context"
	"fmt"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/abstractions"
)

type Handler struct {
	store abstractions.Store
}

func NewHandler(store abstractions.Store) *Handler {
	return &Handler{store: store}
}

func (h *Handler) Handle(ctx context.Context, query Query) (domain.Result[application.UserPermissions], error) {
	perms, found, err := h.store.QueryUserPermissions(ctx, query.IdentityID)
	if err != nil {
		return domain.Result[application.UserPermissions]{}, err
	}
	if !found {
		return domain.Failure[application.UserPermissions](
			domain.NewNotFound("Users.PermissionsNotFound", fmt.Sprintf("No active permissions found for identity '%s'.", query.IdentityID)),
		), nil
	}
	return domain.Success(perms), nil
}
