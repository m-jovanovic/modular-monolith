package presentation

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	ordapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/presentation/orders"
)

type Endpoints struct {
	svc   *ordapp.Service
	guard *presentation.Guard
}

func NewEndpoints(svc *ordapp.Service, guard *presentation.Guard) *Endpoints {
	return &Endpoints{svc: svc, guard: guard}
}

func (e *Endpoints) MapRoutes(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/orders", e.guard.RequirePermission(PermOrdersCreate, orders.PlaceOrderHandler(e.svc)))
	mux.HandleFunc("GET /api/orders", e.guard.RequirePermission(PermOrdersRead, orders.GetOrdersHandler(e.svc, PermOrdersManage)))
	mux.HandleFunc("GET /api/orders/overview", e.guard.RequirePermission(PermOrdersRead, orders.GetOrdersOverviewHandler(e.svc)))
	mux.HandleFunc("GET /api/orders/{id}", e.guard.RequirePermission(PermOrdersRead, orders.GetOrderByIDHandler(e.svc)))
	mux.HandleFunc("POST /api/orders/{id}/cancel", e.guard.RequirePermission(PermOrdersCreate, orders.CancelOrderHandler(e.svc)))
}
