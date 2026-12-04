package updatecustomerprofile

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/abstractions"
)

type Handler struct {
	store abstractions.Store
}

func NewHandler(store abstractions.Store) *Handler {
	return &Handler{store: store}
}

func (h *Handler) Handle(ctx context.Context, cmd Command) error {
	existing, err := h.store.GetCustomerByID(ctx, cmd.UserID)
	if err != nil {
		return err
	}
	if existing == nil {
		return nil
	}
	existing.UpdateName(cmd.FirstName, cmd.LastName)
	return h.store.UpsertCustomer(ctx, existing)
}
