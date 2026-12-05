package features

import (
	"context"
	"net/http"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/database"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
)

type CreateProductCommand struct {
	CategoryID           uuid.UUID
	SKU                  string
	Name                 string
	Description          string
	UnitPrice            float64
	Currency             string
	WeightGrams          int
	InitialStockQuantity int
	ReorderThreshold     int
	PublishImmediately   bool
}

type CreateProductHandler struct {
	db    *database.DB
	clock application.Clock
}

func NewCreateProductHandler(db *database.DB, clock application.Clock) *CreateProductHandler {
	return &CreateProductHandler{db: db, clock: clock}
}

func (h *CreateProductHandler) Handle(ctx context.Context, cmd CreateProductCommand) (domain.Result[uuid.UUID], error) {
	var verrs []domain.Error
	if cmd.CategoryID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("CategoryId.Invalid", "CategoryId is required."))
	}
	skuTrim := strings.TrimSpace(cmd.SKU)
	if skuTrim == "" || len(skuTrim) > 40 || !slugAndSKURegex.MatchString(skuTrim) {
		verrs = append(verrs, domain.NewValidationFieldError("Sku.Invalid", "SKU is required, up to 40 characters, matching ^[a-zA-Z0-9-]+$."))
	}
	if strings.TrimSpace(cmd.Name) == "" || len(strings.TrimSpace(cmd.Name)) > 200 {
		verrs = append(verrs, domain.NewValidationFieldError("Name.Invalid", "Product name is required and must not exceed 200 characters."))
	}
	if len(cmd.Description) > 2000 {
		verrs = append(verrs, domain.NewValidationFieldError("Description.Invalid", "Description must not exceed 2000 characters."))
	}
	if cmd.UnitPrice <= 0 {
		verrs = append(verrs, domain.NewValidationFieldError("UnitPrice.Invalid", "Unit price must be greater than zero."))
	}
	curTrim := strings.TrimSpace(cmd.Currency)
	if len(curTrim) != 3 {
		verrs = append(verrs, domain.NewValidationFieldError("Currency.Invalid", "Currency must be a 3-letter ISO code."))
	}
	if cmd.WeightGrams <= 0 {
		verrs = append(verrs, domain.NewValidationFieldError("WeightGrams.Invalid", "WeightGrams must be greater than zero."))
	}
	if cmd.InitialStockQuantity < 0 {
		verrs = append(verrs, domain.NewValidationFieldError("InitialStockQuantity.Invalid", "InitialStockQuantity must be >= 0."))
	}
	if cmd.ReorderThreshold < 0 {
		verrs = append(verrs, domain.NewValidationFieldError("ReorderThreshold.Invalid", "ReorderThreshold must be >= 0."))
	}
	if len(verrs) > 0 {
		return domain.Failure[uuid.UUID](domain.NewValidation(verrs...)), nil
	}

	cat, err := h.db.GetCategoryByID(ctx, cmd.CategoryID)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	if cat == nil {
		return domain.Failure[uuid.UUID](catdomain.ErrCategoryNotFound(cmd.CategoryID)), nil
	}

	normSKU := strings.ToUpper(skuTrim)
	dup, err := h.db.ProductExistsBySKU(ctx, normSKU)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	if dup {
		return domain.Failure[uuid.UUID](catdomain.ErrDuplicateSKU(normSKU)), nil
	}

	now := h.clock.NowUTC()
	draftRes := catdomain.CreateDraftProduct(
		cmd.CategoryID,
		normSKU,
		cmd.Name,
		cmd.Description,
		cmd.UnitPrice,
		curTrim,
		cmd.WeightGrams,
		cmd.InitialStockQuantity,
		cmd.ReorderThreshold,
		now,
	)
	if draftRes.IsFailure() {
		return domain.Failure[uuid.UUID](draftRes.Error()), nil
	}
	prod := draftRes.Value()

	if cmd.PublishImmediately {
		pubRes := prod.Publish(now)
		if pubRes.IsFailure() {
			return domain.Failure[uuid.UUID](pubRes.Error()), nil
		}
	}

	if err := h.db.InsertProduct(ctx, prod); err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	return domain.Success(prod.ID), nil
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

func CreateProductEndpoint(h *CreateProductHandler) http.HandlerFunc {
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

		res, err := h.Handle(r.Context(), CreateProductCommand{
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
