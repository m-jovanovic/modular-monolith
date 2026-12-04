package openpurchaseorder

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/abstractions"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
)

func Handle(ctx context.Context, store abstractions.Store, clock application.Clock, cmd Command) (domain.Result[uuid.UUID], error) {
	result := invdomain.NewPurchaseOrder(cmd.ProductID, cmd.Supplier, cmd.Quantity, clock.NowUTC())
	if result.IsFailure() {
		return domain.Failure[uuid.UUID](result.Error()), nil
	}
	order := result.Value()
	out := domain.Success(order.ID)
	err := store.ExecuteInTx(ctx, func(txCtx context.Context) error {
		items, err := store.GetByProductIDsForUpdate(txCtx, []uuid.UUID{cmd.ProductID})
		if err != nil {
			return err
		}
		item := items[cmd.ProductID]
		if item == nil {
			out = domain.Failure[uuid.UUID](invdomain.ErrStockItemNotFound(cmd.ProductID))
			return nil
		}
		if item.IsDiscontinued {
			out = domain.Failure[uuid.UUID](invdomain.ErrPurchaseOrderDiscontinued)
			return nil
		}
		return store.InsertPurchaseOrder(txCtx, order)
	})
	return out, err
}
