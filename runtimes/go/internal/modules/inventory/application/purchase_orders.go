package application

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/purchaseorders/cancelpurchaseorder"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/purchaseorders/getpurchaseorders"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/purchaseorders/openpurchaseorder"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/purchaseorders/receivepurchaseorder"
)

func (s *Service) GetPurchaseOrders(ctx context.Context) ([]getpurchaseorders.Response, error) {
	return getpurchaseorders.Handle(ctx, s.store)
}

func (s *Service) OpenPurchaseOrder(ctx context.Context, cmd openpurchaseorder.Command) (domain.Result[uuid.UUID], error) {
	return openpurchaseorder.Handle(ctx, s.store, s.clock, cmd)
}

func (s *Service) ReceivePurchaseOrder(ctx context.Context, cmd receivepurchaseorder.Command) (domain.Result[struct{}], error) {
	return receivepurchaseorder.Handle(ctx, s.store, s.clock, cmd)
}

func (s *Service) CancelPurchaseOrder(ctx context.Context, cmd cancelpurchaseorder.Command) (domain.Result[struct{}], error) {
	return cancelpurchaseorder.Handle(ctx, s.store, s.clock, cmd)
}
