package getusers

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/abstractions"
)

type Handler struct {
	store abstractions.Store
}

func NewHandler(store abstractions.Store) *Handler {
	return &Handler{store: store}
}

func (h *Handler) Handle(ctx context.Context, _ Query) (domain.Result[[]abstractions.UserResponse], error) {
	list, err := h.store.QueryAllUsers(ctx)
	if err != nil {
		return domain.Result[[]abstractions.UserResponse]{}, err
	}
	if list == nil {
		list = make([]abstractions.UserResponse, 0)
	}
	return domain.Success(list), nil
}
