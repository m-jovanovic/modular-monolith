package presentation

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/presentation/movements"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/presentation/purchaseorders"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/presentation/stock"
)

type Endpoints struct {
	svc   *invapp.Service
	guard *presentation.Guard
}

func NewEndpoints(svc *invapp.Service, guard *presentation.Guard) *Endpoints {
	return &Endpoints{svc: svc, guard: guard}
}

func (e *Endpoints) MapRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/inventory/purchase-orders", e.guard.RequirePermission(PermInventoryModify, purchaseorders.GetPurchaseOrdersHandler(e.svc)))
	mux.HandleFunc("POST /api/inventory/purchase-orders", e.guard.RequirePermission(PermInventoryModify, purchaseorders.OpenPurchaseOrderHandler(e.svc)))
	mux.HandleFunc("POST /api/inventory/purchase-orders/{id}/receive", e.guard.RequirePermission(PermInventoryModify, purchaseorders.ReceivePurchaseOrderHandler(e.svc)))
	mux.HandleFunc("POST /api/inventory/purchase-orders/{id}/cancel", e.guard.RequirePermission(PermInventoryModify, purchaseorders.CancelPurchaseOrderHandler(e.svc)))
	mux.HandleFunc("GET /api/inventory/stock", stock.GetStockItemsHandler(e.svc))
	mux.HandleFunc("GET /api/inventory/stock/{productId}", stock.GetStockByProductHandler(e.svc))
	mux.HandleFunc("POST /api/inventory/stock/{productId}/restock", e.guard.RequirePermission(PermInventoryModify, stock.RestockItemHandler(e.svc)))
	mux.HandleFunc("PUT /api/inventory/stock/{productId}/adjust", e.guard.RequirePermission(PermInventoryModify, stock.AdjustStockHandler(e.svc)))
	mux.HandleFunc("GET /api/inventory/movements", e.guard.RequirePermission(PermInventoryRead, movements.GetStockMovementsHandler(e.svc)))
}
