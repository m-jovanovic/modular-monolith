package catalog

import (
	"context"
	"errors"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	catapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application"
)

func (s *Store) QueryCategories(ctx context.Context) ([]catapp.CategoryResponse, error) {
	const sql = `
		SELECT c.id, c.slug, c.name, c.description, COUNT(p.id)::int, c.created_at_utc
		FROM catalog.categories c
		LEFT JOIN catalog.products p ON p.category_id = c.id
		GROUP BY c.id, c.slug, c.name, c.description, c.created_at_utc
		ORDER BY c.name ASC`

	rows, err := s.pool.Query(ctx, sql)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := make([]catapp.CategoryResponse, 0)
	for rows.Next() {
		var id uuid.UUID
		var slug, name, desc string
		var count int
		var createdAt time.Time
		if err := rows.Scan(&id, &slug, &name, &desc, &count, &createdAt); err != nil {
			return nil, err
		}
		out = append(out, catapp.CategoryResponse{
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

func (s *Store) QueryProductByID(ctx context.Context, id uuid.UUID) (*catapp.ProductResponse, error) {
	const sql = `
		SELECT p.id, p.category_id, c.name, p.sku, p.name, p.description, p.unit_price::float8,
		       p.currency, p.weight_grams, p.initial_stock_quantity, p.reorder_threshold,
		       p.status, p.created_at_utc, p.updated_at_utc
		FROM catalog.products p
		JOIN catalog.categories c ON c.id = p.category_id
		WHERE p.id = $1`

	var pid, cid uuid.UUID
	var r catapp.ProductResponse
	var createdAt, updatedAt time.Time
	err := s.pool.QueryRow(ctx, sql, id).Scan(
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
	)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	r.ID = pid.String()
	r.CategoryID = cid.String()
	r.UnitPrice = domain.RoundMoney(r.UnitPrice)
	r.CreatedAtUTC = domain.FormatUTC(createdAt)
	r.UpdatedAtUTC = domain.FormatUTC(updatedAt)
	return &r, nil
}

func (s *Store) SearchProducts(
	ctx context.Context,
	search string,
	categoryID *uuid.UUID,
	status string,
	page, pageSize int,
) (application.PagedList[catapp.ProductResponse], error) {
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
	if err := s.pool.QueryRow(ctx, countSQL, categoryID, statusPtr, searchPtr).Scan(&totalCount); err != nil {
		return application.PagedList[catapp.ProductResponse]{}, err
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

	rows, err := s.pool.Query(ctx, itemsSQL, categoryID, statusPtr, searchPtr, pageSize, offset)
	if err != nil {
		return application.PagedList[catapp.ProductResponse]{}, err
	}
	defer rows.Close()

	items := make([]catapp.ProductResponse, 0)
	for rows.Next() {
		var pid, cid uuid.UUID
		var r catapp.ProductResponse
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
			return application.PagedList[catapp.ProductResponse]{}, err
		}
		r.ID = pid.String()
		r.CategoryID = cid.String()
		r.UnitPrice = domain.RoundMoney(r.UnitPrice)
		r.CreatedAtUTC = domain.FormatUTC(createdAt)
		r.UpdatedAtUTC = domain.FormatUTC(updatedAt)
		items = append(items, r)
	}
	if err := rows.Err(); err != nil {
		return application.PagedList[catapp.ProductResponse]{}, err
	}
	return application.NewPagedList(items, page, pageSize, totalCount), nil
}
