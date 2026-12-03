package presentation

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	shpapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application"
)

const (
	permShipmentsRead   = "shipments:read"
	permShipmentsManage = "shipments:manage"
)

type Endpoints struct {
	svc   *shpapp.Service
	guard *presentation.Guard
}

func NewEndpoints(svc *shpapp.Service, guard *presentation.Guard) *Endpoints {
	return &Endpoints{svc: svc, guard: guard}
}

func (e *Endpoints) MapRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/shipments", e.guard.RequirePermission(permShipmentsRead, e.handleGetShipments))
	mux.HandleFunc("GET /api/shipments/{id}", e.guard.RequirePermission(permShipmentsRead, e.handleGetShipmentByID))
	mux.HandleFunc("POST /api/shipments/{id}/start-picking", e.guard.RequirePermission(permShipmentsManage, e.handleStartPicking))
	mux.HandleFunc("POST /api/shipments/{id}/pack", e.guard.RequirePermission(permShipmentsManage, e.handlePack))
	mux.HandleFunc("POST /api/shipments/{id}/dispatch", e.guard.RequirePermission(permShipmentsManage, e.handleDispatch))
	mux.HandleFunc("POST /api/shipments/{id}/deliver", e.guard.RequirePermission(permShipmentsManage, e.handleDeliver))
}

func (e *Endpoints) handleGetShipments(w http.ResponseWriter, r *http.Request) {
	res, err := e.svc.GetShipments(r.Context(), r.URL.Query().Get("status"))
	if err != nil {
		presentation.WriteUnexpectedError(w, err)
		return
	}
	if res.IsFailure() {
		presentation.WriteProblem(w, res.Error())
		return
	}
	presentation.WriteJSON(w, http.StatusOK, res.Value())
}

func (e *Endpoints) handleGetShipmentByID(w http.ResponseWriter, r *http.Request) {
	id, ok := presentation.ParsePathUUID(w, r, "id")
	if !ok {
		return
	}
	res, err := e.svc.GetShipmentByID(r.Context(), id)
	if err != nil {
		presentation.WriteUnexpectedError(w, err)
		return
	}
	if res.IsFailure() {
		presentation.WriteProblem(w, res.Error())
		return
	}
	presentation.WriteJSON(w, http.StatusOK, res.Value())
}

func (e *Endpoints) handleStartPicking(w http.ResponseWriter, r *http.Request) {
	id, ok := presentation.ParsePathUUID(w, r, "id")
	if !ok {
		return
	}
	res, err := e.svc.StartPicking(r.Context(), id)
	if err != nil {
		presentation.WriteUnexpectedError(w, err)
		return
	}
	if res.IsFailure() {
		presentation.WriteProblem(w, res.Error())
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (e *Endpoints) handlePack(w http.ResponseWriter, r *http.Request) {
	id, ok := presentation.ParsePathUUID(w, r, "id")
	if !ok {
		return
	}
	res, err := e.svc.MarkPacked(r.Context(), id)
	if err != nil {
		presentation.WriteUnexpectedError(w, err)
		return
	}
	if res.IsFailure() {
		presentation.WriteProblem(w, res.Error())
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

type dispatchRequest struct {
	Carrier      string  `json:"carrier"`
	TrackingCode *string `json:"trackingCode"`
}

func (e *Endpoints) handleDispatch(w http.ResponseWriter, r *http.Request) {
	id, ok := presentation.ParsePathUUID(w, r, "id")
	if !ok {
		return
	}
	var req dispatchRequest
	if verr, ok := presentation.DecodeJSON(r, &req); !ok {
		presentation.WriteProblem(w, verr)
		return
	}
	res, err := e.svc.Dispatch(r.Context(), id, req.Carrier, req.TrackingCode)
	if err != nil {
		presentation.WriteUnexpectedError(w, err)
		return
	}
	if res.IsFailure() {
		presentation.WriteProblem(w, res.Error())
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (e *Endpoints) handleDeliver(w http.ResponseWriter, r *http.Request) {
	id, ok := presentation.ParsePathUUID(w, r, "id")
	if !ok {
		return
	}
	res, err := e.svc.ConfirmDelivery(r.Context(), id)
	if err != nil {
		presentation.WriteUnexpectedError(w, err)
		return
	}
	if res.IsFailure() {
		presentation.WriteProblem(w, res.Error())
		return
	}
	w.WriteHeader(http.StatusNoContent)
}
