package presentation

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	shpapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/presentation/shipments"
)

type Endpoints struct {
	svc   *shpapp.Service
	guard *presentation.Guard
}

func NewEndpoints(svc *shpapp.Service, guard *presentation.Guard) *Endpoints {
	return &Endpoints{svc: svc, guard: guard}
}

func (e *Endpoints) MapRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/shipments", e.guard.RequirePermission(PermShipmentsRead, shipments.GetShipmentsHandler(e.svc)))
	mux.HandleFunc("GET /api/shipments/{id}", e.guard.RequirePermission(PermShipmentsRead, shipments.GetShipmentByIDHandler(e.svc)))
	mux.HandleFunc("POST /api/shipments/{id}/start-picking", e.guard.RequirePermission(PermShipmentsManage, shipments.StartPickingHandler(e.svc)))
	mux.HandleFunc("POST /api/shipments/{id}/pack", e.guard.RequirePermission(PermShipmentsManage, shipments.MarkPackedHandler(e.svc)))
	mux.HandleFunc("POST /api/shipments/{id}/dispatch", e.guard.RequirePermission(PermShipmentsManage, shipments.DispatchShipmentHandler(e.svc)))
	mux.HandleFunc("POST /api/shipments/{id}/deliver", e.guard.RequirePermission(PermShipmentsManage, shipments.ConfirmDeliveryHandler(e.svc)))
}
