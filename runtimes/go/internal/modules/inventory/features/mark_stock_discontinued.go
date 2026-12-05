package features

import (
	"context"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	catcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/database"
)

type MarkStockDiscontinuedCommand struct {
	ProductID uuid.UUID
}

type MarkStockDiscontinuedHandler struct {
	db    *database.DB
	clock application.Clock
}

func NewMarkStockDiscontinuedHandler(db *database.DB, clock application.Clock) *MarkStockDiscontinuedHandler {
	return &MarkStockDiscontinuedHandler{db: db, clock: clock}
}

func (h *MarkStockDiscontinuedHandler) Handle(ctx context.Context, cmd MarkStockDiscontinuedCommand) error {
	return h.db.ExecuteInTx(ctx, func(txCtx context.Context) error {
		locked, err := h.db.GetStockItemsForUpdate(txCtx, []uuid.UUID{cmd.ProductID})
		if err != nil {
			return err
		}
		item := locked[cmd.ProductID]
		if item == nil {
			return nil
		}
		item.MarkDiscontinued(h.clock.NowUTC())
		return h.db.SaveStockMutation(txCtx, item, nil)
	})
}

type ProductDiscontinuedIntegrationEventHandler struct {
	handler *MarkStockDiscontinuedHandler
}

func NewProductDiscontinuedIntegrationEventHandler(handler *MarkStockDiscontinuedHandler) *ProductDiscontinuedIntegrationEventHandler {
	return &ProductDiscontinuedIntegrationEventHandler{handler: handler}
}

func (h *ProductDiscontinuedIntegrationEventHandler) Handle(ctx context.Context, _ pgx.Tx, evt catcontracts.ProductDiscontinuedIntegrationEvent) error {
	return h.handler.Handle(ctx, MarkStockDiscontinuedCommand{ProductID: evt.ProductID})
}
