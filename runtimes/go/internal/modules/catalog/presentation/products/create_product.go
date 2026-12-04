package products

import (
	"net/http"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	catapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application"
)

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

func CreateProductHandler(svc *catapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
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

		res, err := svc.CreateProduct(r.Context(), catapp.CreateProductCommand{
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
}
