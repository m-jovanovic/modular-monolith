package features

import (
	"context"

	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/database"
	shpcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/contracts"
)

// MarkOrderFulfilmentStartedHandler stops an order from being cancelled once the warehouse starts picking it.
type MarkOrderFulfilmentStartedHandler struct {
	db    *database.DB
	clock common.Clock
}

func NewMarkOrderFulfilmentStartedHandler(db *database.DB, clock common.Clock) *MarkOrderFulfilmentStartedHandler {
	return &MarkOrderFulfilmentStartedHandler{db: db, clock: clock}
}

func (h *MarkOrderFulfilmentStartedHandler) Handle(ctx context.Context, _ pgx.Tx, evt shpcontracts.ShipmentFulfilmentStartedIntegrationEvent) error {
	order, err := h.db.GetOrder(ctx, evt.OrderID)
	if err != nil || order == nil {
		return err
	}
	order.MarkFulfilmentStarted(h.clock.NowUTC())
	return h.db.SaveOrder(ctx, order)
}
