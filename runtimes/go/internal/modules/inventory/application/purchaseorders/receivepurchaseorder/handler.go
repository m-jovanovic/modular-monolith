package receivepurchaseorder

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/abstractions"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
)

func Handle(ctx context.Context, store abstractions.Store, clock application.Clock, cmd Command) (domain.Result[struct{}], error) {
	input := invdomain.NewPurchaseReceipt(cmd.Quantity, cmd.ReceiptReference)
	if input.IsFailure() {
		return domain.FailureUnit(input.Error()), nil
	}
	receipt := input.Value()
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

		recorded, err := store.GetReceiptQuantity(txCtx, order.ID, receipt.Reference)
		if err != nil {
			return err
		}
		if recorded > 0 {
			if recorded != receipt.Quantity {
				out = domain.FailureUnit(invdomain.ErrReceiptReferenceConflict)
			}
			return nil
		}
		items, err := store.GetByProductIDsForUpdate(txCtx, []uuid.UUID{order.ProductID})
		if err != nil {
			return err
		}
		item := items[order.ProductID]
		if item == nil {
			out = domain.FailureUnit(invdomain.ErrStockItemNotFound(order.ProductID))
			return nil
		}
		if item.IsDiscontinued {
			out = domain.FailureUnit(invdomain.ErrPurchaseOrderDiscontinued)
			return nil
		}

		now := clock.NowUTC()
		out = order.Receive(receipt, now)
		if out.IsFailure() {
			return nil
		}
		movement := item.Restock(receipt.Quantity, receipt.Reference, now)
		if movement.IsFailure() {
			out = domain.FailureUnit(movement.Error())
			return nil
		}
		mv := movement.Value()
		if err := store.SaveStockMutation(txCtx, item, &mv); err != nil {
			return err
		}
		if err := store.InsertReceipt(txCtx, order.ID, receipt); err != nil {
			return err
		}
		return store.UpdatePurchaseOrder(txCtx, order)
	})
	return out, err
}
