package infrastructure

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	catapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
	catpres "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/publicapi"
)

const SchemaName = "catalog"

var catalogOutboxQueries = infrastructure.OutboxSQL{
	InsertMessageSQL: `
		INSERT INTO catalog.outbox_messages (id, type, content, trace_parent, occurred_on_utc, processed_on_utc, error)
		VALUES ($1, $2, $3, $4, $5, NULL, NULL)`,
	FetchPendingSQL: `
		SELECT id, type, content, trace_parent
		FROM catalog.outbox_messages
		WHERE processed_on_utc IS NULL
		ORDER BY occurred_on_utc ASC
		LIMIT $1
		FOR UPDATE SKIP LOCKED`,
	FetchConsumersSQL: `
		SELECT name
		FROM catalog.outbox_message_consumers
		WHERE outbox_message_id = $1`,
	InsertConsumerSQL: `
		INSERT INTO catalog.outbox_message_consumers (outbox_message_id, name)
		VALUES ($1, $2)
		ON CONFLICT DO NOTHING`,
	MarkProcessedSQL: `
		UPDATE catalog.outbox_messages
		SET processed_on_utc = $1, error = $2
		WHERE id = $3`,
	CountUnprocessedSQL: `
		SELECT COUNT(*)
		FROM catalog.outbox_messages
		WHERE processed_on_utc IS NULL`,
}

const catalogMigrationDDL = `
CREATE SCHEMA IF NOT EXISTS catalog;

CREATE TABLE IF NOT EXISTS catalog.schema_migrations (
    version varchar(150) PRIMARY KEY,
    applied_at_utc timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS catalog.outbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    trace_parent varchar(128) NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NULL,
    error varchar(2000) NULL
);
CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
    ON catalog.outbox_messages (processed_on_utc, occurred_on_utc);

CREATE TABLE IF NOT EXISTS catalog.outbox_message_consumers (
    outbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (outbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS catalog.inbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS catalog.inbox_message_consumers (
    inbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (inbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS catalog.categories (
    id uuid PRIMARY KEY,
    slug varchar(80) NOT NULL,
    name varchar(120) NOT NULL,
    description varchar(500) NOT NULL,
    created_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_categories_slug ON catalog.categories (slug);

CREATE TABLE IF NOT EXISTS catalog.products (
    id uuid PRIMARY KEY,
    category_id uuid NOT NULL REFERENCES catalog.categories(id) ON DELETE RESTRICT,
    sku varchar(40) NOT NULL,
    name varchar(200) NOT NULL,
    description varchar(2000) NOT NULL,
    unit_price numeric(18,2) NOT NULL,
    currency varchar(3) NOT NULL,
    weight_grams integer NOT NULL,
    initial_stock_quantity integer NOT NULL,
    reorder_threshold integer NOT NULL,
    status varchar(30) NOT NULL,
    created_at_utc timestamptz NOT NULL,
    updated_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_products_sku ON catalog.products (sku);
CREATE INDEX IF NOT EXISTS ix_products_category_id ON catalog.products (category_id);
CREATE INDEX IF NOT EXISTS ix_products_status_category_id ON catalog.products (status, category_id);

INSERT INTO catalog.schema_migrations (version)
VALUES ('20261202105245_InitialCreate')
ON CONFLICT DO NOTHING;
`

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	_, err := pool.Exec(ctx, catalogMigrationDDL)
	return err
}

type postgresStore struct {
	pool   *pgxpool.Pool
	signal *infrastructure.OutboxSignal
}

func (s *postgresStore) CategoryExistsBySlug(ctx context.Context, slug string) (bool, error) {
	const sql = `SELECT EXISTS (SELECT 1 FROM catalog.categories WHERE slug = $1)`
	var exists bool
	err := s.pool.QueryRow(ctx, sql, slug).Scan(&exists)
	return exists, err
}

func (s *postgresStore) GetCategoryByID(ctx context.Context, id uuid.UUID) (*catdomain.Category, error) {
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

func (s *postgresStore) InsertCategory(ctx context.Context, cat *catdomain.Category) error {
	const sql = `
		INSERT INTO catalog.categories (id, slug, name, description, created_at_utc)
		VALUES ($1, $2, $3, $4, $5)`
	_, err := s.pool.Exec(ctx, sql, cat.ID, cat.Slug, cat.Name, cat.Description, cat.CreatedAtUTC)
	return err
}

func (s *postgresStore) QueryCategories(ctx context.Context) ([]catapp.CategoryResponse, error) {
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

func (s *postgresStore) ProductExistsBySKU(ctx context.Context, sku string) (bool, error) {
	const sql = `SELECT EXISTS (SELECT 1 FROM catalog.products WHERE sku = $1)`
	var exists bool
	err := s.pool.QueryRow(ctx, sql, sku).Scan(&exists)
	return exists, err
}

func (s *postgresStore) GetProductByID(ctx context.Context, id uuid.UUID) (*catdomain.Product, error) {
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

func (s *postgresStore) InsertProduct(ctx context.Context, p *catdomain.Product) error {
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
	if err := infrastructure.InsertOutboxEvents(ctx, tx, catalogOutboxQueries.InsertMessageSQL, events); err != nil {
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

func (s *postgresStore) SaveProduct(ctx context.Context, p *catdomain.Product) error {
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
	if err := infrastructure.InsertOutboxEvents(ctx, tx, catalogOutboxQueries.InsertMessageSQL, events); err != nil {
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

func (s *postgresStore) QueryProductByID(ctx context.Context, id uuid.UUID) (*catapp.ProductResponse, error) {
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

func (s *postgresStore) SearchProducts(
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

type catalogPublicAPIImpl struct {
	pool *pgxpool.Pool
}

func (c *catalogPublicAPIImpl) GetActiveProductsByIDs(ctx context.Context, productIDs []uuid.UUID) (map[uuid.UUID]publicapi.ProductSnapshot, error) {
	result := make(map[uuid.UUID]publicapi.ProductSnapshot)
	if len(productIDs) == 0 {
		return result, nil
	}

	const sql = `
		SELECT id, sku, name, unit_price::float8, currency, weight_grams
		FROM catalog.products
		WHERE id = ANY($1) AND status = 'Active'`

	rows, err := c.pool.Query(ctx, sql, productIDs)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	for rows.Next() {
		var snap publicapi.ProductSnapshot
		if err := rows.Scan(&snap.ProductID, &snap.SKU, &snap.Name, &snap.UnitPrice, &snap.Currency, &snap.WeightGrams); err != nil {
			return nil, err
		}
		snap.UnitPrice = domain.RoundMoney(snap.UnitPrice)
		result[snap.ProductID] = snap
	}
	return result, rows.Err()
}

type Module struct {
	Service   *catapp.Service
	PublicAPI publicapi.CatalogPublicAPI
	Endpoints *catpres.Endpoints
	Outbox    *infrastructure.OutboxProcessor
}

func NewModule(
	pool *pgxpool.Pool,
	clock application.Clock,
	eventBus application.EventBus,
	guard *presentation.Guard,
	tracer application.SpanRecorder,
) *Module {
	signal := infrastructure.NewOutboxSignal()
	store := &postgresStore{pool: pool, signal: signal}
	svc := catapp.NewService(store, clock, eventBus)
	pubAPI := &catalogPublicAPIImpl{pool: pool}
	endpoints := catpres.NewEndpoints(svc, guard)

	dispatchers := map[string][]infrastructure.DomainEventDispatcher{
		catdomain.EventTypeProductPublished: {
			{
				HandlerName: "ProductPublishedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt catdomain.ProductPublishedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleProductPublishedDomainEvent(ctx, evt)
				},
			},
		},
		catdomain.EventTypeProductPriceUpdated: {
			{
				HandlerName: "ProductPriceUpdatedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt catdomain.ProductPriceUpdatedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleProductPriceUpdatedDomainEvent(ctx, evt)
				},
			},
		},
		catdomain.EventTypeProductDiscontinued: {
			{
				HandlerName: "ProductDiscontinuedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt catdomain.ProductDiscontinuedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleProductDiscontinuedDomainEvent(ctx, evt)
				},
			},
		},
	}

	outbox := infrastructure.NewOutboxProcessor("Catalog", pool, catalogOutboxQueries, signal, dispatchers, tracer)
	return &Module{
		Service:   svc,
		PublicAPI: pubAPI,
		Endpoints: endpoints,
		Outbox:    outbox,
	}
}
