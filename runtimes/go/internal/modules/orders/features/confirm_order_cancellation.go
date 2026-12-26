package features

import (
	"context"

	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/database"
	shpcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/contracts"
)

// ConfirmOrderCancellationHandler completes a cancellation Shipments accepted.
type ConfirmOrderCancellationHandler struct {
	db    *database.DB
	clock common.Clock
}

func NewConfirmOrderCancellationHandler(db *database.DB, clock common.Clock) *ConfirmOrderCancellationHandler {
	return &ConfirmOrderCancellationHandler{db: db, clock: clock}
}

func (h *ConfirmOrderCancellationHandler) Handle(ctx context.Context, _ pgx.Tx, evt shpcontracts.OrderCancellationAcceptedIntegrationEvent) error {
	order, err := h.db.GetOrder(ctx, evt.OrderID)
	if err != nil || order == nil {
		return err
	}
	order.ConfirmCancellation(h.clock.NowUTC())
	return h.db.SaveOrder(ctx, order)
}
