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

type CreateCategoryCommand struct {
	Slug        string
	Name        string
	Description string
}

type CreateCategoryHandler struct {
	db    *database.DB
	clock application.Clock
}

func NewCreateCategoryHandler(db *database.DB, clock application.Clock) *CreateCategoryHandler {
	return &CreateCategoryHandler{db: db, clock: clock}
}

func (h *CreateCategoryHandler) Handle(ctx context.Context, cmd CreateCategoryCommand) (domain.Result[uuid.UUID], error) {
	var verrs []domain.Error
	slugTrim := strings.TrimSpace(cmd.Slug)
	if slugTrim == "" || len(slugTrim) > 80 || !slugAndSKURegex.MatchString(slugTrim) {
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
	exists, err := h.db.CategoryExistsBySlug(ctx, normSlug)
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
	if err := h.db.InsertCategory(ctx, res.Value()); err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	return domain.Success(res.Value().ID), nil
}

type createCategoryRequest struct {
	Slug        string  `json:"slug"`
	Name        string  `json:"name"`
	Description *string `json:"description"`
}

func CreateCategoryEndpoint(h *CreateCategoryHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		var req createCategoryRequest
		if verr, ok := presentation.DecodeJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}
		desc := ""
		if req.Description != nil {
			desc = *req.Description
		}

		res, err := h.Handle(r.Context(), CreateCategoryCommand{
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
}
