package presentation

import (
	"net/http"
	"strconv"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
)

const (
	permInventoryRead   = "inventory:read"
	permInventoryModify = "inventory:modify"
)

type Endpoints struct {
	svc   *invapp.Service
	guard *presentation.Guard
}

func NewEndpoints(svc *invapp.Service, guard *presentation.Guard) *Endpoints {
	return &Endpoints{svc: svc, guard: guard}
}

func (e *Endpoints) MapRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/inventory/stock", e.handleGetStockItems)
	mux.HandleFunc("GET /api/inventory/stock/{productId}", e.handleGetStockByProduct)
	mux.HandleFunc("POST /api/inventory/stock/{productId}/restock", e.guard.RequirePermission(permInventoryModify, e.handleRestock))
	mux.HandleFunc("PUT /api/inventory/stock/{productId}/adjust", e.guard.RequirePermission(permInventoryModify, e.handleAdjust))
	mux.HandleFunc("GET /api/inventory/movements", e.guard.RequirePermission(permInventoryRead, e.handleGetMovements))
}

func (e *Endpoints) handleGetStockItems(w http.ResponseWriter, r *http.Request) {
	lowStockOnly, _ := strconv.ParseBool(r.URL.Query().Get("lowStockOnly"))
	res, err := e.svc.GetStockItems(r.Context(), lowStockOnly)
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

func (e *Endpoints) handleGetStockByProduct(w http.ResponseWriter, r *http.Request) {
	productID, ok := presentation.ParsePathUUID(w, r, "productId")
	if !ok {
		return
	}
	res, err := e.svc.GetStockByProduct(r.Context(), productID)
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

type restockRequest struct {
	Quantity  int     `json:"quantity"`
	Reference *string `json:"reference"`
}

func (e *Endpoints) handleRestock(w http.ResponseWriter, r *http.Request) {
	productID, ok := presentation.ParsePathUUID(w, r, "productId")
	if !ok {
		return
	}
	var req restockRequest
	if verr, ok := presentation.DecodeJSON(r, &req); !ok {
		presentation.WriteProblem(w, verr)
		return
	}
	ref := ""
	if req.Reference != nil {
		ref = *req.Reference
	}
	res, err := e.svc.RestockItem(r.Context(), productID, req.Quantity, ref)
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

type adjustRequest struct {
	QuantityDelta    int    `json:"quantityDelta"`
	ReorderThreshold *int   `json:"reorderThreshold"`
	Reason           string `json:"reason"`
}

func (e *Endpoints) handleAdjust(w http.ResponseWriter, r *http.Request) {
	productID, ok := presentation.ParsePathUUID(w, r, "productId")
	if !ok {
		return
	}
	var req adjustRequest
	if verr, ok := presentation.DecodeJSON(r, &req); !ok {
		presentation.WriteProblem(w, verr)
		return
	}
	res, err := e.svc.AdjustStock(r.Context(), productID, req.QuantityDelta, req.ReorderThreshold, req.Reason)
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

func (e *Endpoints) handleGetMovements(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	var productID *uuid.UUID
	if raw := strings.TrimSpace(q.Get("productId")); raw != "" {
		if parsed, err := uuid.Parse(raw); err == nil && parsed != uuid.Nil {
			productID = &parsed
		}
	}
	limit := 50
	if l, err := strconv.Atoi(q.Get("limit")); err == nil && l > 0 {
		limit = l
	}
	res, err := e.svc.GetStockMovements(r.Context(), productID, limit)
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
