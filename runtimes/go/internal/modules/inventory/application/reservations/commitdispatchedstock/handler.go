package commitdispatchedstock

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/abstractions"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
)

type Handler struct {
	store abstractions.Store
	clock application.Clock
}

func NewHandler(store abstractions.Store, clock application.Clock) *Handler {
	return &Handler{store: store, clock: clock}
}

func (h *Handler) Handle(ctx context.Context, cmd Command) error {
	return h.store.ExecuteInTx(ctx, func(txCtx context.Context) error {
		reservation, err := h.store.GetReservationByOrderID(txCtx, cmd.OrderID)
		if err != nil {
			return err
		}
		if reservation == nil || reservation.Status != invdomain.ReservationStatusReserved {
			return nil
		}

		rawIDs := make([]uuid.UUID, 0, len(reservation.Lines))
		for _, l := range reservation.Lines {
			rawIDs = append(rawIDs, l.ProductID)
		}
		locked, err := h.store.GetByProductIDsForUpdate(txCtx, abstractions.DistinctSortedUUIDs(rawIDs))
		if err != nil {
			return err
		}

		now := h.clock.NowUTC()
		if !reservation.MarkCommitted(now) {
			return nil
		}

		var mutated []*invdomain.StockItem
		var movements []invdomain.StockMovement
		for _, line := range reservation.Lines {
			if stockItem, ok := locked[line.ProductID]; ok && stockItem != nil {
				mv := stockItem.CommitDispatch(line.Quantity, cmd.ShipmentNumber, now)
				mutated = append(mutated, stockItem)
				movements = append(movements, mv)
			}
		}

		return h.store.SaveReservationBatch(txCtx, mutated, movements, reservation, false)
	})
}
