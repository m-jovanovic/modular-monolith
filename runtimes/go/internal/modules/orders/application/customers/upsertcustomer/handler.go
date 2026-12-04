package upsertcustomer

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/abstractions"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
)

type Handler struct {
	store abstractions.Store
	clock application.Clock
}

func NewHandler(store abstractions.Store, clock application.Clock) *Handler {
	return &Handler{store: store, clock: clock}
}

func (h *Handler) Handle(ctx context.Context, cmd Command) error {
	existing, err := h.store.GetCustomerByID(ctx, cmd.UserID)
	if err != nil {
		return err
	}
	if existing == nil {
		c := orddomain.CreateCustomer(cmd.UserID, cmd.Email, cmd.FirstName, cmd.LastName, h.clock.NowUTC())
		return h.store.UpsertCustomer(ctx, c)
	}
	existing.UpdateName(cmd.FirstName, cmd.LastName)
	return h.store.UpsertCustomer(ctx, existing)
}
