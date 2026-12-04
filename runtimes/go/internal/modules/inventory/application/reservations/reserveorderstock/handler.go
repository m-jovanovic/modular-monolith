package reserveorderstock

import (
	"context"
	"fmt"
	"strings"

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
		existing, err := h.store.GetReservationByOrderID(txCtx, cmd.OrderID)
		if err != nil {
			return err
		}
		if existing != nil {
			return nil
		}

		now := h.clock.NowUTC()
		rawIDs := make([]uuid.UUID, 0, len(cmd.Lines))
		for _, l := range cmd.Lines {
			rawIDs = append(rawIDs, l.ProductID)
		}
		sortedIDs := abstractions.DistinctSortedUUIDs(rawIDs)
		locked, err := h.store.GetByProductIDsForUpdate(txCtx, sortedIDs)
		if err != nil {
			return err
		}

		var shortages []string
		for _, line := range cmd.Lines {
			stockItem, ok := locked[line.ProductID]
			if !ok || stockItem == nil {
				shortages = append(shortages, fmt.Sprintf("SKU '%s' has not been provisioned in warehouse inventory.", line.SKU))
				continue
			}
			if stockItem.AvailableQuantity() < line.Quantity {
				shortages = append(shortages, fmt.Sprintf("SKU '%s' requested %d but only %d available.", line.SKU, line.Quantity, stockItem.AvailableQuantity()))
			}
		}

		if len(shortages) > 0 {
			rejected := invdomain.CreateRejectedReservation(
				cmd.OrderID,
				cmd.OrderNumber,
				cmd.RecipientName,
				cmd.ShippingStreet,
				cmd.ShippingCity,
				cmd.ShippingCountry,
				cmd.ShippingPostalCode,
				strings.Join(shortages, " "),
				now,
			)
			return h.store.SaveReservationBatch(txCtx, nil, nil, rejected, true)
		}

		mutated := make([]*invdomain.StockItem, 0, len(cmd.Lines))
		movements := make([]invdomain.StockMovement, 0, len(cmd.Lines))
		snapshots := make([]invdomain.ReservedLineSnapshot, 0, len(cmd.Lines))

		for _, line := range cmd.Lines {
			stockItem := locked[line.ProductID]
			mvRes := stockItem.Reserve(line.Quantity, cmd.OrderNumber, now)
			if mvRes.IsFailure() {
				return fmt.Errorf("reserve invariant error: %s", mvRes.Error().Error())
			}
			mutated = append(mutated, stockItem)
			movements = append(movements, mvRes.Value())
			snapshots = append(snapshots, invdomain.ReservedLineSnapshot{
				ProductID:   line.ProductID,
				SKU:         stockItem.SKU,
				ProductName: stockItem.ProductName,
				Quantity:    line.Quantity,
			})
		}

		reservation := invdomain.CreateReservedReservation(
			cmd.OrderID,
			cmd.OrderNumber,
			cmd.RecipientName,
			cmd.ShippingStreet,
			cmd.ShippingCity,
			cmd.ShippingCountry,
			cmd.ShippingPostalCode,
			snapshots,
			now,
			cmd.CustomerID,
		)
		return h.store.SaveReservationBatch(txCtx, mutated, movements, reservation, true)
	})
}
