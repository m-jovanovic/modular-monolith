package createproduct

import (
	"context"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application/abstractions"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
)

type Handler struct {
	store abstractions.Store
	clock application.Clock
}

func NewHandler(store abstractions.Store, clock application.Clock) *Handler {
	return &Handler{store: store, clock: clock}
}

func (h *Handler) Handle(ctx context.Context, cmd Command) (domain.Result[uuid.UUID], error) {
	var verrs []domain.Error
	if cmd.CategoryID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("CategoryId.Invalid", "CategoryId is required."))
	}
	skuTrim := strings.TrimSpace(cmd.SKU)
	if skuTrim == "" || len(skuTrim) > 40 || !abstractions.SlugAndSKURegex.MatchString(skuTrim) {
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

	cat, err := h.store.GetCategoryByID(ctx, cmd.CategoryID)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	if cat == nil {
		return domain.Failure[uuid.UUID](catdomain.ErrCategoryNotFound(cmd.CategoryID)), nil
	}

	normSKU := strings.ToUpper(skuTrim)
	dup, err := h.store.ProductExistsBySKU(ctx, normSKU)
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

	if err := h.store.InsertProduct(ctx, prod); err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	return domain.Success(prod.ID), nil
}
