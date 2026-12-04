package createshipmentfororder

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application/abstractions"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

type Handler struct {
	store abstractions.Store
	clock application.Clock
}

func NewHandler(store abstractions.Store, clock application.Clock) *Handler {
	return &Handler{store: store, clock: clock}
}

func (h *Handler) Handle(ctx context.Context, cmd Command) error {
	existing, err := h.store.GetByOrderID(ctx, cmd.OrderID)
	if err != nil || existing != nil {
		return err
	}

	sh := shpdomain.CreateShipment(
		cmd.OrderID,
		cmd.OrderNumber,
		cmd.RecipientName,
		cmd.ShippingStreet,
		cmd.ShippingCity,
		cmd.ShippingCountry,
		cmd.ShippingPostalCode,
		cmd.Items,
		h.clock.NowUTC(),
	)
	sh.CustomerID = cmd.CustomerID
	return h.store.InsertShipment(ctx, sh)
}
