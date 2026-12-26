package features

import (
	"context"

	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	invcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/database"
)

type ConfirmOrderStockHandler struct {
	db    *database.DB
	clock common.Clock
}

func NewConfirmOrderStockHandler(db *database.DB, clock common.Clock) *ConfirmOrderStockHandler {
	return &ConfirmOrderStockHandler{db: db, clock: clock}
}

func (h *ConfirmOrderStockHandler) Handle(ctx context.Context, _ pgx.Tx, evt invcontracts.OrderStockReservedIntegrationEvent) error {
	order, err := h.db.GetOrder(ctx, evt.OrderID)
	if err != nil || order == nil {
		return err
	}
	order.ConfirmStock(h.clock.NowUTC())
	return h.db.SaveOrder(ctx, order)
}
