package features

import (
	"context"

	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/database"
	shpcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/contracts"
)

type MarkOrderShippedHandler struct {
	db    *database.DB
	clock common.Clock
}

func NewMarkOrderShippedHandler(db *database.DB, clock common.Clock) *MarkOrderShippedHandler {
	return &MarkOrderShippedHandler{db: db, clock: clock}
}

func (h *MarkOrderShippedHandler) Handle(ctx context.Context, _ pgx.Tx, evt shpcontracts.ShipmentDispatchedIntegrationEvent) error {
	order, err := h.db.GetOrder(ctx, evt.OrderID)
	if err != nil || order == nil {
		return err
	}
	order.MarkShipped(evt.Carrier, evt.TrackingCode, h.clock.NowUTC())
	return h.db.SaveOrder(ctx, order)
}
