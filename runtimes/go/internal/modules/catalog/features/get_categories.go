package features

import (
	"context"
	"net/http"
	"slices"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
)

type GetCategoriesQuery struct{}

type CategoryResponse struct {
	ID           string `json:"id"`
	Slug         string `json:"slug"`
	Name         string `json:"name"`
	Description  string `json:"description"`
	ProductCount int    `json:"productCount"`
	CreatedAtUTC string `json:"createdAtUtc"`
}

type GetCategoriesHandler struct {
	pool *pgxpool.Pool
}

func NewGetCategoriesHandler(pool *pgxpool.Pool) *GetCategoriesHandler {
	return &GetCategoriesHandler{pool: pool}
}

func (h *GetCategoriesHandler) Handle(ctx context.Context, _ GetCategoriesQuery) (domain.Result[[]CategoryResponse], error) {
	cats, err := queryCategories(ctx, h.pool)
	if err != nil {
		return domain.Result[[]CategoryResponse]{}, err
	}
	return domain.Success(cats), nil
}

func GetCategoriesEndpoint(h *GetCategoriesHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		res, err := h.Handle(r.Context(), GetCategoriesQuery{})
		web.WriteOK(w, res, err)
	}
}

func queryCategories(ctx context.Context, pool *pgxpool.Pool) ([]CategoryResponse, error) {
	const sql = `
		SELECT c.id, c.slug, c.name, c.description, COALESCE(p.product_count, 0), c.created_at_utc
		FROM catalog.categories c
		LEFT JOIN (
			SELECT category_id, COUNT(*)::int AS product_count
			FROM catalog.products
			GROUP BY category_id
		) p ON p.category_id = c.id
		ORDER BY c.name ASC`

	rows, err := pool.Query(ctx, sql)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := make([]CategoryResponse, 0)
	for rows.Next() {
		var id uuid.UUID
		var slug, name, desc string
		var count int
		var createdAt time.Time
		if err := rows.Scan(&id, &slug, &name, &desc, &count, &createdAt); err != nil {
			return nil, err
		}
		out = append(out, CategoryResponse{
			ID:           id.String(),
			Slug:         slug,
			Name:         name,
			Description:  desc,
			ProductCount: count,
			CreatedAtUTC: domain.FormatUTC(createdAt),
		})
	}
	return out, rows.Err()
}

// SeedEntry identifies a category (empty SKU) or a product under that category.
type SeedEntry struct{ Slug, SKU string }

// CanSeed checks for a strict prefix of the planned writes in one bounded snapshot.
func (h *GetCategoriesHandler) CanSeed(ctx context.Context, plan []SeedEntry) (bool, error) {
	rows, err := h.pool.Query(ctx, `
		SELECT slug, '' AS sku FROM catalog.categories
		UNION ALL
		SELECT c.slug, p.sku FROM catalog.products p JOIN catalog.categories c ON c.id = p.category_id
		LIMIT $1`, len(plan))
	if err != nil {
		return false, err
	}
	existing, err := pgx.CollectRows(rows, pgx.RowToStructByPos[SeedEntry])
	if err != nil || len(existing) == len(plan) {
		return false, err
	}
	for _, expected := range plan[:len(existing)] {
		if !slices.Contains(existing, expected) {
			return false, nil
		}
	}
	return true, nil
}
