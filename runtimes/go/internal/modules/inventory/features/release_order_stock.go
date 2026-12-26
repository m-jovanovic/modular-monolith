package features

import (
	"context"
	"fmt"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/database"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
	shpcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/contracts"
)

type ReleaseOrderStockCommand struct {
	OrderID     uuid.UUID
	OrderNumber string
}

type ReleaseOrderStockHandler struct {
	db    *database.DB
	clock common.Clock
}

func NewReleaseOrderStockHandler(db *database.DB, clock common.Clock) *ReleaseOrderStockHandler {
	return &ReleaseOrderStockHandler{db: db, clock: clock}
}

func (h *ReleaseOrderStockHandler) Handle(ctx context.Context, cmd ReleaseOrderStockCommand) error {
	return h.db.ExecuteInTx(ctx, func(txCtx context.Context) error {
		reservation, err := h.db.GetReservation(txCtx, cmd.OrderID)
		if err != nil {
			return err
		}
		if reservation == nil || reservation.Status != invdomain.ReservationStatusReserved {
			return nil
		}

		now := h.clock.NowUTC()
		reservation.MarkReleased(now)
		return applyToReservedLines(txCtx, h.db, reservation, func(item *invdomain.StockItem, quantity int) invdomain.StockMovement {
			return item.ReleaseReservation(quantity, cmd.OrderNumber, now)
		})
	})
}

// applyToReservedLines locks the stock items of the reservation, applies change to each line's item and saves
// the items, their movements and the reservation together.
func applyToReservedLines(
	ctx context.Context,
	db *database.DB,
	reservation *invdomain.StockReservation,
	change func(item *invdomain.StockItem, quantity int) invdomain.StockMovement,
) error {
	productIDs := make([]uuid.UUID, 0, len(reservation.Lines))
	for _, line := range reservation.Lines {
		productIDs = append(productIDs, line.ProductID)
	}
	locked, err := db.GetStockItemsForUpdate(ctx, productIDs)
	if err != nil {
		return err
	}
	var mutated []*invdomain.StockItem
	var movements []invdomain.StockMovement
	for _, line := range reservation.Lines {
		item, ok := locked[line.ProductID]
		if !ok {
			return fmt.Errorf("reservation %s references missing stock for product %s", reservation.ID, line.ProductID)
		}
		movements = append(movements, change(item, line.Quantity))
		mutated = append(mutated, item)
	}
	return db.SaveReservationBatch(ctx, mutated, movements, reservation, false)
}

// OrderCancellationAcceptedIntegrationEventHandler releases stock only once Shipments has accepted the cancellation,
// so goods the warehouse is already picking are never released and sold a second time.
type OrderCancellationAcceptedIntegrationEventHandler struct {
	handler *ReleaseOrderStockHandler
}

func NewOrderCancellationAcceptedIntegrationEventHandler(handler *ReleaseOrderStockHandler) *OrderCancellationAcceptedIntegrationEventHandler {
	return &OrderCancellationAcceptedIntegrationEventHandler{handler: handler}
}

func (h *OrderCancellationAcceptedIntegrationEventHandler) Handle(ctx context.Context, tx pgx.Tx, evt shpcontracts.OrderCancellationAcceptedIntegrationEvent) error {
	if err := database.LockOrder(ctx, tx, evt.OrderID); err != nil {
		return err
	}
	if err := database.RecordCancellation(ctx, tx, evt.OrderID); err != nil {
		return err
	}
	return h.handler.Handle(ctx, ReleaseOrderStockCommand{
		OrderID:     evt.OrderID,
		OrderNumber: evt.OrderNumber,
	})
}
