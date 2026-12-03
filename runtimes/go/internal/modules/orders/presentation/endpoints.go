package presentation

import (
	"net/http"
	"strconv"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	ordapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application"
)

const (
	permOrdersRead   = "orders:read"
	permOrdersCreate = "orders:create"
	permOrdersManage = "orders:manage"
)

type Endpoints struct {
	svc   *ordapp.Service
	guard *presentation.Guard
}

func NewEndpoints(svc *ordapp.Service, guard *presentation.Guard) *Endpoints {
	return &Endpoints{svc: svc, guard: guard}
}

func (e *Endpoints) MapRoutes(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/orders", e.guard.RequirePermission(permOrdersCreate, e.handlePlaceOrder))
	mux.HandleFunc("GET /api/orders", e.guard.RequirePermission(permOrdersRead, e.handleGetOrders))
	mux.HandleFunc("GET /api/orders/overview", e.guard.RequirePermission(permOrdersRead, e.handleGetOverview))
	mux.HandleFunc("GET /api/orders/{id}", e.guard.RequirePermission(permOrdersRead, e.handleGetOrderByID))
	mux.HandleFunc("POST /api/orders/{id}/cancel", e.guard.RequirePermission(permOrdersCreate, e.handleCancelOrder))
}

type orderLineInput struct {
	ProductID string `json:"productId"`
	Quantity  int    `json:"quantity"`
}

type placeOrderRequest struct {
	RecipientName      *string          `json:"recipientName"`
	ShippingStreet     string           `json:"shippingStreet"`
	ShippingCity       string           `json:"shippingCity"`
	ShippingCountry    string           `json:"shippingCountry"`
	ShippingPostalCode string           `json:"shippingPostalCode"`
	Items              []orderLineInput `json:"items"`
}

func (e *Endpoints) handlePlaceOrder(w http.ResponseWriter, r *http.Request) {
	principal, ok := presentation.PrincipalFromContext(r.Context())
	if !ok {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}

	var req placeOrderRequest
	if verr, ok := presentation.DecodeJSON(r, &req); !ok {
		presentation.WriteProblem(w, verr)
		return
	}

	lines := make([]ordapp.PlaceOrderLineRequest, 0, len(req.Items))
	for _, i := range req.Items {
		pid, _ := uuid.Parse(strings.TrimSpace(i.ProductID))
		lines = append(lines, ordapp.PlaceOrderLineRequest{
			ProductID: pid,
			Quantity:  i.Quantity,
		})
	}

	recipient := ""
	if req.RecipientName != nil {
		recipient = *req.RecipientName
	}

	res, err := e.svc.PlaceOrder(r.Context(), ordapp.PlaceOrderCommand{
		CustomerID:         principal.UserID,
		FallbackEmail:      principal.Email,
		RecipientName:      recipient,
		ShippingStreet:     req.ShippingStreet,
		ShippingCity:       req.ShippingCity,
		ShippingCountry:    req.ShippingCountry,
		ShippingPostalCode: req.ShippingPostalCode,
		Items:              lines,
	})
	if err != nil {
		presentation.WriteUnexpectedError(w, err)
		return
	}
	if res.IsFailure() {
		presentation.WriteProblem(w, res.Error())
		return
	}

	idStr := res.Value().String()
	w.Header().Set("Location", "/api/orders/"+idStr)
	presentation.WriteJSON(w, http.StatusCreated, map[string]string{"orderId": idStr})
}

func (e *Endpoints) handleGetOrders(w http.ResponseWriter, r *http.Request) {
	principal, ok := presentation.PrincipalFromContext(r.Context())
	if !ok {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}

	q := r.URL.Query()
	mineOnly, _ := strconv.ParseBool(q.Get("mineOnly"))
	canManageAll := principal.HasPermission(permOrdersManage)

	var filterCustomerID *uuid.UUID
	if mineOnly || !canManageAll {
		cid := principal.UserID
		filterCustomerID = &cid
	}

	page := 1
	if p, err := strconv.Atoi(q.Get("page")); err == nil && p > 0 {
		page = p
	}
	pageSize := 25
	if ps, err := strconv.Atoi(q.Get("pageSize")); err == nil && ps > 0 {
		pageSize = ps
	}

	res, err := e.svc.GetOrders(r.Context(), filterCustomerID, q.Get("status"), page, pageSize)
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

func (e *Endpoints) handleGetOrderByID(w http.ResponseWriter, r *http.Request) {
	id, ok := presentation.ParsePathUUID(w, r, "id")
	if !ok {
		return
	}
	res, err := e.svc.GetOrderByID(r.Context(), id)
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

func (e *Endpoints) handleGetOverview(w http.ResponseWriter, r *http.Request) {
	res, err := e.svc.GetOrdersOverview(r.Context())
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

type cancelOrderRequest struct {
	Reason *string `json:"reason"`
}

func (e *Endpoints) handleCancelOrder(w http.ResponseWriter, r *http.Request) {
	id, ok := presentation.ParsePathUUID(w, r, "id")
	if !ok {
		return
	}
	var req cancelOrderRequest
	if verr, ok := presentation.DecodeOptionalJSON(r, &req); !ok {
		presentation.WriteProblem(w, verr)
		return
	}
	reason := "Cancelled via API"
	if req.Reason != nil && strings.TrimSpace(*req.Reason) != "" {
		reason = *req.Reason
	}

	res, err := e.svc.CancelOrder(r.Context(), id, reason)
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
