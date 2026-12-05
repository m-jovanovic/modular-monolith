package features

import (
	"context"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
)

type SearchProductsQuery struct {
	Search     string
	CategoryID *uuid.UUID
	Status     string
	Page       int
	PageSize   int
}

type SearchProductsHandler struct {
	pool *pgxpool.Pool
}

func NewSearchProductsHandler(pool *pgxpool.Pool) *SearchProductsHandler {
	return &SearchProductsHandler{pool: pool}
}

func (h *SearchProductsHandler) Handle(ctx context.Context, query SearchProductsQuery) (domain.Result[application.PagedList[ProductResponse]], error) {
	page := query.Page
	if page < 1 {
		page = 1
	}
	pageSize := query.PageSize
	if pageSize < 1 {
		pageSize = 1
	}
	if pageSize > 100 {
		pageSize = 100
	}
	paged, err := searchProducts(ctx, h.pool, query.Search, query.CategoryID, query.Status, page, pageSize)
	if err != nil {
		return domain.Result[application.PagedList[ProductResponse]]{}, err
	}
	return domain.Success(paged), nil
}

func SearchProductsEndpoint(h *SearchProductsHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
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

		res, err := h.Handle(r.Context(), SearchProductsQuery{Search: search, CategoryID: categoryID, Status: status, Page: page, PageSize: pageSize})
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
}

func searchProducts(
	ctx context.Context,
	pool *pgxpool.Pool,
	search string,
	categoryID *uuid.UUID,
	status string,
	page, pageSize int,
) (application.PagedList[ProductResponse], error) {
	var searchPtr *string
	if strings.TrimSpace(search) != "" {
		pat := "%" + strings.TrimSpace(search) + "%"
		searchPtr = &pat
	}
	var statusPtr *string
	if strings.TrimSpace(status) != "" {
		st := strings.TrimSpace(status)
		statusPtr = &st
	}
	offset := (page - 1) * pageSize

	const countSQL = `
		SELECT COUNT(*)::int
		FROM catalog.products p
		WHERE ($1::uuid IS NULL OR p.category_id = $1)
		  AND ($2::text IS NULL OR p.status = $2)
		  AND ($3::text IS NULL OR p.name ILIKE $3 OR p.sku ILIKE $3)`
	var totalCount int
	if err := pool.QueryRow(ctx, countSQL, categoryID, statusPtr, searchPtr).Scan(&totalCount); err != nil {
		return application.PagedList[ProductResponse]{}, err
	}

	const itemsSQL = `
		SELECT p.id, p.category_id, c.name, p.sku, p.name, p.description, p.unit_price::float8,
		       p.currency, p.weight_grams, p.initial_stock_quantity, p.reorder_threshold,
		       p.status, p.created_at_utc, p.updated_at_utc
		FROM catalog.products p
		JOIN catalog.categories c ON c.id = p.category_id
		WHERE ($1::uuid IS NULL OR p.category_id = $1)
		  AND ($2::text IS NULL OR p.status = $2)
		  AND ($3::text IS NULL OR p.name ILIKE $3 OR p.sku ILIKE $3)
		ORDER BY p.created_at_utc DESC
		LIMIT $4 OFFSET $5`

	rows, err := pool.Query(ctx, itemsSQL, categoryID, statusPtr, searchPtr, pageSize, offset)
	if err != nil {
		return application.PagedList[ProductResponse]{}, err
	}
	defer rows.Close()

	items := make([]ProductResponse, 0)
	for rows.Next() {
		var pid, cid uuid.UUID
		var r ProductResponse
		var createdAt, updatedAt time.Time
		if err := rows.Scan(
			&pid,
			&cid,
			&r.CategoryName,
			&r.SKU,
			&r.Name,
			&r.Description,
			&r.UnitPrice,
			&r.Currency,
			&r.WeightGrams,
			&r.InitialStockQuantity,
			&r.ReorderThreshold,
			&r.Status,
			&createdAt,
			&updatedAt,
		); err != nil {
			return application.PagedList[ProductResponse]{}, err
		}
		r.ID = pid.String()
		r.CategoryID = cid.String()
		r.UnitPrice = domain.RoundMoney(r.UnitPrice)
		r.CreatedAtUTC = domain.FormatUTC(createdAt)
		r.UpdatedAtUTC = domain.FormatUTC(updatedAt)
		items = append(items, r)
	}
	if err := rows.Err(); err != nil {
		return application.PagedList[ProductResponse]{}, err
	}
	return application.NewPagedList(items, page, pageSize, totalCount), nil
}
