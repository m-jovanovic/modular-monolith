package features

import (
	"context"

	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	invcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/database"
)

type RejectOrderStockHandler struct {
	db    *database.DB
	clock common.Clock
}

func NewRejectOrderStockHandler(db *database.DB, clock common.Clock) *RejectOrderStockHandler {
	return &RejectOrderStockHandler{db: db, clock: clock}
}

func (h *RejectOrderStockHandler) Handle(ctx context.Context, _ pgx.Tx, evt invcontracts.OrderStockRejectedIntegrationEvent) error {
	order, err := h.db.GetOrder(ctx, evt.OrderID)
	if err != nil || order == nil {
		return err
	}
	order.RejectNoStock(evt.Reason, h.clock.NowUTC())
	return h.db.SaveOrder(ctx, order)
}
