package features

import (
	"context"
	"net/http"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/database"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
)

type UpdateProductPriceCommand struct {
	ProductID uuid.UUID
	UnitPrice float64
}

type UpdateProductPriceHandler struct {
	db    *database.DB
	clock application.Clock
}

func NewUpdateProductPriceHandler(db *database.DB, clock application.Clock) *UpdateProductPriceHandler {
	return &UpdateProductPriceHandler{db: db, clock: clock}
}

func (h *UpdateProductPriceHandler) Handle(ctx context.Context, cmd UpdateProductPriceCommand) (domain.Result[struct{}], error) {
	var verrs []domain.Error
	if cmd.ProductID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("ProductId.Invalid", "ProductId is required."))
	}
	if cmd.UnitPrice <= 0 {
		verrs = append(verrs, domain.NewValidationFieldError("UnitPrice.Invalid", "Unit price must be greater than zero."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	prod, err := h.db.GetProductByID(ctx, cmd.ProductID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if prod == nil {
		return domain.FailureUnit(catdomain.ErrProductNotFound(cmd.ProductID)), nil
	}

	res := prod.UpdatePrice(cmd.UnitPrice, h.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := h.db.SaveProduct(ctx, prod); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

type ProductPriceUpdatedDomainEventHandler struct {
	eventBus application.EventBus
}

func NewProductPriceUpdatedDomainEventHandler(eventBus application.EventBus) *ProductPriceUpdatedDomainEventHandler {
	return &ProductPriceUpdatedDomainEventHandler{eventBus: eventBus}
}

func (h *ProductPriceUpdatedDomainEventHandler) Handle(ctx context.Context, evt catdomain.ProductPriceUpdatedDomainEvent) error {
	return h.eventBus.Publish(ctx, contracts.ProductPriceUpdatedIntegrationEvent{
		ID:                evt.ID,
		OccurredAtUTC:     evt.OccurredAtUTC,
		ProductID:         evt.ProductID,
		SKU:               evt.SKU,
		PreviousUnitPrice: evt.PreviousUnitPrice,
		NewUnitPrice:      evt.NewUnitPrice,
		Currency:          evt.Currency,
	})
}

type updateProductPriceRequest struct {
	UnitPrice float64 `json:"unitPrice"`
}

func UpdateProductPriceEndpoint(h *UpdateProductPriceHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := presentation.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}
		var req updateProductPriceRequest
		if verr, ok := presentation.DecodeJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}
		res, err := h.Handle(r.Context(), UpdateProductPriceCommand{ProductID: id, UnitPrice: req.UnitPrice})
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
}
