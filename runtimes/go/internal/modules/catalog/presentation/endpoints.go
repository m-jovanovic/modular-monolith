package presentation

import (
	"net/http"
	"strconv"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	catapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application"
)

const permCatalogModify = "catalog:modify"

type Endpoints struct {
	svc   *catapp.Service
	guard *presentation.Guard
}

func NewEndpoints(svc *catapp.Service, guard *presentation.Guard) *Endpoints {
	return &Endpoints{svc: svc, guard: guard}
}

func (e *Endpoints) MapRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/catalog/categories", e.handleGetCategories)
	mux.HandleFunc("POST /api/catalog/categories", e.guard.RequirePermission(permCatalogModify, e.handleCreateCategory))
	mux.HandleFunc("GET /api/catalog/products", e.handleSearchProducts)
	mux.HandleFunc("GET /api/catalog/products/{id}", e.handleGetProductByID)
	mux.HandleFunc("POST /api/catalog/products", e.guard.RequirePermission(permCatalogModify, e.handleCreateProduct))
	mux.HandleFunc("POST /api/catalog/products/{id}/publish", e.guard.RequirePermission(permCatalogModify, e.handlePublishProduct))
	mux.HandleFunc("PUT /api/catalog/products/{id}", e.guard.RequirePermission(permCatalogModify, e.handleUpdateProductDetails))
	mux.HandleFunc("PUT /api/catalog/products/{id}/price", e.guard.RequirePermission(permCatalogModify, e.handleUpdateProductPrice))
	mux.HandleFunc("POST /api/catalog/products/{id}/discontinue", e.guard.RequirePermission(permCatalogModify, e.handleDiscontinueProduct))
}

func (e *Endpoints) handleGetCategories(w http.ResponseWriter, r *http.Request) {
	res, err := e.svc.GetCategories(r.Context())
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

type createCategoryRequest struct {
	Slug        string  `json:"slug"`
	Name        string  `json:"name"`
	Description *string `json:"description"`
}

func (e *Endpoints) handleCreateCategory(w http.ResponseWriter, r *http.Request) {
	var req createCategoryRequest
	if verr, ok := presentation.DecodeJSON(r, &req); !ok {
		presentation.WriteProblem(w, verr)
		return
	}
	desc := ""
	if req.Description != nil {
		desc = *req.Description
	}

	res, err := e.svc.CreateCategory(r.Context(), catapp.CreateCategoryCommand{
		Slug:        req.Slug,
		Name:        req.Name,
		Description: desc,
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
	w.Header().Set("Location", "/api/catalog/categories/"+idStr)
	presentation.WriteJSON(w, http.StatusCreated, map[string]string{"categoryId": idStr})
}

func (e *Endpoints) handleSearchProducts(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	search := q.Get("search")
	status := q.Get("status")

	var categoryID *uuid.UUID
	if rawCat := strings.TrimSpace(q.Get("categoryId")); rawCat != "" {
		parsed, err := uuid.Parse(rawCat)
		if err == nil && parsed != uuid.Nil {
			categoryID = &parsed
		}
	}

	page := 1
	if p, err := strconv.Atoi(q.Get("page")); err == nil && p > 0 {
		page = p
	}
	pageSize := 25
	if ps, err := strconv.Atoi(q.Get("pageSize")); err == nil && ps > 0 {
		pageSize = ps
	}

	res, err := e.svc.SearchProducts(r.Context(), search, categoryID, status, page, pageSize)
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

func (e *Endpoints) handleGetProductByID(w http.ResponseWriter, r *http.Request) {
	id, ok := presentation.ParsePathUUID(w, r, "id")
	if !ok {
		return
	}
	res, err := e.svc.GetProductByID(r.Context(), id)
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

type createProductRequest struct {
	CategoryID           string  `json:"categoryId"`
	SKU                  string  `json:"sku"`
	Name                 string  `json:"name"`
	Description          *string `json:"description"`
	UnitPrice            float64 `json:"unitPrice"`
	Currency             *string `json:"currency"`
	WeightGrams          int     `json:"weightGrams"`
	InitialStockQuantity *int    `json:"initialStockQuantity"`
	ReorderThreshold     *int    `json:"reorderThreshold"`
	PublishImmediately   *bool   `json:"publishImmediately"`
}

func (e *Endpoints) handleCreateProduct(w http.ResponseWriter, r *http.Request) {
	var req createProductRequest
	if verr, ok := presentation.DecodeJSON(r, &req); !ok {
		presentation.WriteProblem(w, verr)
		return
	}

	catID, _ := uuid.Parse(strings.TrimSpace(req.CategoryID))
	desc := ""
	if req.Description != nil {
		desc = *req.Description
	}
	currency := "USD"
	if req.Currency != nil && strings.TrimSpace(*req.Currency) != "" {
		currency = *req.Currency
	}
	initialStock := 0
	if req.InitialStockQuantity != nil {
		initialStock = *req.InitialStockQuantity
	}
	reorder := 5
	if req.ReorderThreshold != nil {
		reorder = *req.ReorderThreshold
	}
	publishImmediately := true
	if req.PublishImmediately != nil {
		publishImmediately = *req.PublishImmediately
	}

	res, err := e.svc.CreateProduct(r.Context(), catapp.CreateProductCommand{
		CategoryID:           catID,
		SKU:                  req.SKU,
		Name:                 req.Name,
		Description:          desc,
		UnitPrice:            req.UnitPrice,
		Currency:             currency,
		WeightGrams:          req.WeightGrams,
		InitialStockQuantity: initialStock,
		ReorderThreshold:     reorder,
		PublishImmediately:   publishImmediately,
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
	w.Header().Set("Location", "/api/catalog/products/"+idStr)
	presentation.WriteJSON(w, http.StatusCreated, map[string]string{"productId": idStr})
}

func (e *Endpoints) handlePublishProduct(w http.ResponseWriter, r *http.Request) {
	id, ok := presentation.ParsePathUUID(w, r, "id")
	if !ok {
		return
	}
	res, err := e.svc.PublishProduct(r.Context(), id)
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

type updateProductDetailsRequest struct {
	Name        string  `json:"name"`
	Description *string `json:"description"`
	WeightGrams int     `json:"weightGrams"`
}

func (e *Endpoints) handleUpdateProductDetails(w http.ResponseWriter, r *http.Request) {
	id, ok := presentation.ParsePathUUID(w, r, "id")
	if !ok {
		return
	}
	var req updateProductDetailsRequest
	if verr, ok := presentation.DecodeJSON(r, &req); !ok {
		presentation.WriteProblem(w, verr)
		return
	}
	desc := ""
	if req.Description != nil {
		desc = *req.Description
	}
	res, err := e.svc.UpdateProductDetails(r.Context(), catapp.UpdateProductDetailsCommand{
		ProductID:   id,
		Name:        req.Name,
		Description: desc,
		WeightGrams: req.WeightGrams,
	})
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

type updateProductPriceRequest struct {
	UnitPrice float64 `json:"unitPrice"`
}

func (e *Endpoints) handleUpdateProductPrice(w http.ResponseWriter, r *http.Request) {
	id, ok := presentation.ParsePathUUID(w, r, "id")
	if !ok {
		return
	}
	var req updateProductPriceRequest
	if verr, ok := presentation.DecodeJSON(r, &req); !ok {
		presentation.WriteProblem(w, verr)
		return
	}
	res, err := e.svc.UpdateProductPrice(r.Context(), id, req.UnitPrice)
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

func (e *Endpoints) handleDiscontinueProduct(w http.ResponseWriter, r *http.Request) {
	id, ok := presentation.ParsePathUUID(w, r, "id")
	if !ok {
		return
	}
	res, err := e.svc.DiscontinueProduct(r.Context(), id)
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
