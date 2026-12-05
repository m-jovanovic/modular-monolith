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

type UpdateProductDetailsCommand struct {
	ProductID   uuid.UUID
	Name        string
	Description string
	WeightGrams int
}

type UpdateProductDetailsHandler struct {
	db    *database.DB
	clock application.Clock
}

func NewUpdateProductDetailsHandler(db *database.DB, clock application.Clock) *UpdateProductDetailsHandler {
	return &UpdateProductDetailsHandler{db: db, clock: clock}
}

func (h *UpdateProductDetailsHandler) Handle(ctx context.Context, cmd UpdateProductDetailsCommand) (domain.Result[struct{}], error) {
	var verrs []domain.Error
	if cmd.ProductID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("ProductId.Invalid", "ProductId is required."))
	}
	if strings.TrimSpace(cmd.Name) == "" || len(strings.TrimSpace(cmd.Name)) > 200 {
		verrs = append(verrs, domain.NewValidationFieldError("Name.Invalid", "Name is required and up to 200 characters."))
	}
	if len(cmd.Description) > 2000 {
		verrs = append(verrs, domain.NewValidationFieldError("Description.Invalid", "Description must not exceed 2000 characters."))
	}
	if cmd.WeightGrams <= 0 {
		verrs = append(verrs, domain.NewValidationFieldError("WeightGrams.Invalid", "WeightGrams must be greater than zero."))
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

	res := prod.UpdateDetails(cmd.Name, cmd.Description, cmd.WeightGrams, h.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := h.db.SaveProduct(ctx, prod); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

type updateProductDetailsRequest struct {
	Name        string  `json:"name"`
	Description *string `json:"description"`
	WeightGrams int     `json:"weightGrams"`
}

func UpdateProductDetailsEndpoint(h *UpdateProductDetailsHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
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
		res, err := h.Handle(r.Context(), UpdateProductDetailsCommand{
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
}
