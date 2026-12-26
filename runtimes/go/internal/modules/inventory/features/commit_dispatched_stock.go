package features

import (
	"context"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/database"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
	shpcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/contracts"
)

type CommitDispatchedStockCommand struct {
	OrderID        uuid.UUID
	ShipmentNumber string
}

type CommitDispatchedStockHandler struct {
	db    *database.DB
	clock common.Clock
}

func NewCommitDispatchedStockHandler(db *database.DB, clock common.Clock) *CommitDispatchedStockHandler {
	return &CommitDispatchedStockHandler{db: db, clock: clock}
}

func (h *CommitDispatchedStockHandler) Handle(ctx context.Context, cmd CommitDispatchedStockCommand) error {
	return h.db.ExecuteInTx(ctx, func(txCtx context.Context) error {
		reservation, err := h.db.GetReservation(txCtx, cmd.OrderID)
		if err != nil {
			return err
		}
		if reservation == nil ||
			(reservation.Status != invdomain.ReservationStatusReserved && reservation.Status != invdomain.ReservationStatusReleased) {
			return nil
		}
		wasReleased := reservation.Status == invdomain.ReservationStatusReleased

		now := h.clock.NowUTC()
		reservation.MarkCommitted(now)
		return applyToReservedLines(txCtx, h.db, reservation, func(item *invdomain.StockItem, quantity int) invdomain.StockMovement {
			if wasReleased {
				return item.DispatchReleased(quantity, cmd.ShipmentNumber, now)
			}
			return item.CommitDispatch(quantity, cmd.ShipmentNumber, now)
		})
	})
}

type ShipmentDispatchedIntegrationEventHandler struct {
	handler *CommitDispatchedStockHandler
}

func NewShipmentDispatchedIntegrationEventHandler(handler *CommitDispatchedStockHandler) *ShipmentDispatchedIntegrationEventHandler {
	return &ShipmentDispatchedIntegrationEventHandler{handler: handler}
}

func (h *ShipmentDispatchedIntegrationEventHandler) Handle(ctx context.Context, tx pgx.Tx, evt shpcontracts.ShipmentDispatchedIntegrationEvent) error {
	// Same per-order lock as reserve and release, so a cancellation and a dispatch never interleave.
	if err := database.LockOrder(ctx, tx, evt.OrderID); err != nil {
		return err
	}
	return h.handler.Handle(ctx, CommitDispatchedStockCommand{
		OrderID:        evt.OrderID,
		ShipmentNumber: evt.ShipmentNumber,
	})
}
