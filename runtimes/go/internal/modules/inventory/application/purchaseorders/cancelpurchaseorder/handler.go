package cancelpurchaseorder

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/abstractions"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
)

func Handle(ctx context.Context, store abstractions.Store, clock application.Clock, cmd Command) (domain.Result[struct{}], error) {
	out := domain.SuccessUnit()
	err := store.ExecuteInTx(ctx, func(txCtx context.Context) error {
		order, err := store.GetPurchaseOrderForUpdate(txCtx, cmd.ID)
		if err != nil {
			return err
		}
		if order == nil {
			out = domain.FailureUnit(invdomain.ErrPurchaseOrderNotFound)
			return nil
		}
		if order.Status == invdomain.PurchaseOrderCancelled {
			return nil
		}
		out = order.Cancel(clock.NowUTC())
		if out.IsFailure() {
			return nil
		}
		return store.UpdatePurchaseOrder(txCtx, order)
	})
	return out, err
}
