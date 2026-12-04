package catalog

import (
	"context"
	"errors"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/infrastructure/outbox"
)

type Store struct {
	pool   *pgxpool.Pool
	signal *infrastructure.OutboxSignal
}

func NewStore(pool *pgxpool.Pool, signal *infrastructure.OutboxSignal) *Store {
	return &Store{pool: pool, signal: signal}
}

func (s *Store) CategoryExistsBySlug(ctx context.Context, slug string) (bool, error) {
	const sql = `SELECT EXISTS (SELECT 1 FROM catalog.categories WHERE slug = $1)`
	var exists bool
	err := s.pool.QueryRow(ctx, sql, slug).Scan(&exists)
	return exists, err
}

func (s *Store) GetCategoryByID(ctx context.Context, id uuid.UUID) (*catdomain.Category, error) {
	const sql = `SELECT id, slug, name, description, created_at_utc FROM catalog.categories WHERE id = $1`
	var c catdomain.Category
	err := s.pool.QueryRow(ctx, sql, id).Scan(&c.ID, &c.Slug, &c.Name, &c.Description, &c.CreatedAtUTC)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return &c, nil
}

func (s *Store) InsertCategory(ctx context.Context, cat *catdomain.Category) error {
	const sql = `
		INSERT INTO catalog.categories (id, slug, name, description, created_at_utc)
		VALUES ($1, $2, $3, $4, $5)`
	_, err := s.pool.Exec(ctx, sql, cat.ID, cat.Slug, cat.Name, cat.Description, cat.CreatedAtUTC)
	return err
}

func (s *Store) ProductExistsBySKU(ctx context.Context, sku string) (bool, error) {
	const sql = `SELECT EXISTS (SELECT 1 FROM catalog.products WHERE sku = $1)`
	var exists bool
	err := s.pool.QueryRow(ctx, sql, sku).Scan(&exists)
	return exists, err
}

func (s *Store) GetProductByID(ctx context.Context, id uuid.UUID) (*catdomain.Product, error) {
	const sql = `
		SELECT id, category_id, sku, name, description, unit_price::float8, currency, weight_grams,
		       initial_stock_quantity, reorder_threshold, status, created_at_utc, updated_at_utc
		FROM catalog.products
		WHERE id = $1`
	var p catdomain.Product
	var statusStr string
	err := s.pool.QueryRow(ctx, sql, id).Scan(
		&p.ID,
		&p.CategoryID,
		&p.SKU,
		&p.Name,
		&p.Description,
		&p.UnitPrice,
		&p.Currency,
		&p.WeightGrams,
		&p.InitialStockQuantity,
		&p.ReorderThreshold,
		&statusStr,
		&p.CreatedAtUTC,
		&p.UpdatedAtUTC,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	p.Status = catdomain.ProductStatus(statusStr)
	return &p, nil
}

func (s *Store) InsertProduct(ctx context.Context, p *catdomain.Product) error {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	const sql = `
		INSERT INTO catalog.products (
			id, category_id, sku, name, description, unit_price, currency,
			weight_grams, initial_stock_quantity, reorder_threshold, status,
			created_at_utc, updated_at_utc
		) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13)`
	if _, err := tx.Exec(
		ctx,
		sql,
		p.ID,
		p.CategoryID,
		p.SKU,
		p.Name,
		p.Description,
		p.UnitPrice,
		p.Currency,
		p.WeightGrams,
		p.InitialStockQuantity,
		p.ReorderThreshold,
		string(p.Status),
		p.CreatedAtUTC,
		p.UpdatedAtUTC,
	); err != nil {
		return err
	}

	events := p.DomainEvents()
	if err := infrastructure.InsertOutboxEvents(ctx, tx, outbox.Queries.InsertMessageSQL, events); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	p.ClearDomainEvents()
	if len(events) > 0 {
		s.signal.Notify()
	}
	return nil
}

func (s *Store) SaveProduct(ctx context.Context, p *catdomain.Product) error {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	const sql = `
		UPDATE catalog.products
		SET name = $2, description = $3, unit_price = $4, weight_grams = $5, status = $6, updated_at_utc = $7
		WHERE id = $1`
	if _, err := tx.Exec(
		ctx,
		sql,
		p.ID,
		p.Name,
		p.Description,
		p.UnitPrice,
		p.WeightGrams,
		string(p.Status),
		p.UpdatedAtUTC,
	); err != nil {
		return err
	}

	events := p.DomainEvents()
	if err := infrastructure.InsertOutboxEvents(ctx, tx, outbox.Queries.InsertMessageSQL, events); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	p.ClearDomainEvents()
	if len(events) > 0 {
		s.signal.Notify()
	}
	return nil
}
