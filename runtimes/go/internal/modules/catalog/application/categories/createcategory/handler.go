package createcategory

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
	slugTrim := strings.TrimSpace(cmd.Slug)
	if slugTrim == "" || len(slugTrim) > 80 || !abstractions.SlugAndSKURegex.MatchString(slugTrim) {
		verrs = append(verrs, domain.NewValidationFieldError("Slug.Invalid", "Slug is required, up to 80 characters, matching ^[a-zA-Z0-9-]+$."))
	}
	if strings.TrimSpace(cmd.Name) == "" || len(strings.TrimSpace(cmd.Name)) > 120 {
		verrs = append(verrs, domain.NewValidationFieldError("Name.Invalid", "Category name is required and must not exceed 120 characters."))
	}
	if len(cmd.Description) > 500 {
		verrs = append(verrs, domain.NewValidationFieldError("Description.Invalid", "Description must not exceed 500 characters."))
	}
	if len(verrs) > 0 {
		return domain.Failure[uuid.UUID](domain.NewValidation(verrs...)), nil
	}

	normSlug := strings.ToLower(slugTrim)
	exists, err := h.store.CategoryExistsBySlug(ctx, normSlug)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	if exists {
		return domain.Failure[uuid.UUID](catdomain.ErrCategorySlugExists), nil
	}

	res := catdomain.CreateCategory(normSlug, cmd.Name, cmd.Description, h.clock.NowUTC())
	if res.IsFailure() {
		return domain.Failure[uuid.UUID](res.Error()), nil
	}
	if err := h.store.InsertCategory(ctx, res.Value()); err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	return domain.Success(res.Value().ID), nil
}
