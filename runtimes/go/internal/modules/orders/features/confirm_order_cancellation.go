package features

import (
	"context"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/database"
	shpcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/contracts"
)

type ConfirmOrderCancellationCommand struct {
	OrderID uuid.UUID
}

// ConfirmOrderCancellationHandler completes a cancellation Shipments accepted.
type ConfirmOrderCancellationHandler struct {
	db    *database.DB
	clock common.Clock
}

func NewConfirmOrderCancellationHandler(db *database.DB, clock common.Clock) *ConfirmOrderCancellationHandler {
	return &ConfirmOrderCancellationHandler{db: db, clock: clock}
}

func (h *ConfirmOrderCancellationHandler) Handle(ctx context.Context, cmd ConfirmOrderCancellationCommand) error {
	return h.db.ExecuteInTx(ctx, func(txCtx context.Context) error {
		order, err := h.db.GetOrder(txCtx, cmd.OrderID)
		if err != nil || order == nil {
			return err
		}
		order.ConfirmCancellation(h.clock.NowUTC())
		return h.db.SaveOrder(txCtx, order)
	})
}

type OrderCancellationAcceptedIntegrationEventHandler struct {
	handler *ConfirmOrderCancellationHandler
}

func NewOrderCancellationAcceptedIntegrationEventHandler(handler *ConfirmOrderCancellationHandler) *OrderCancellationAcceptedIntegrationEventHandler {
	return &OrderCancellationAcceptedIntegrationEventHandler{handler: handler}
}

func (h *OrderCancellationAcceptedIntegrationEventHandler) Handle(ctx context.Context, _ pgx.Tx, evt shpcontracts.OrderCancellationAcceptedIntegrationEvent) error {
	return h.handler.Handle(ctx, ConfirmOrderCancellationCommand{OrderID: evt.OrderID})
}
