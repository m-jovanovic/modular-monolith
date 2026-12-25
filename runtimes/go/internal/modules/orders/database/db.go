package database

import (
	"context"
	"errors"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/outbox"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
)

// DB is the orders module database: aggregate persistence and outbox writes.
type DB struct {
	pool   *pgxpool.Pool
	signal *outbox.Signal
}

func NewDB(pool *pgxpool.Pool, signal *outbox.Signal) *DB {
	return &DB{pool: pool, signal: signal}
}

// ExecuteInTx runs fn in one transaction (joining an ambient one), so GetOrder locks the row it reads.
func (s *DB) ExecuteInTx(ctx context.Context, fn func(txCtx context.Context) error) error {
	if _, _, ok := common.AmbientTx(ctx); ok {
		return fn(ctx)
	}
	return common.ExecuteWithNewTx(ctx, s.pool, func(txCtx context.Context, _ pgx.Tx) error { return fn(txCtx) })
}

const findOrderByIdempotencyKeySQL = `SELECT id FROM orders.orders WHERE customer_id = $1 AND idempotency_key = $2`

// FindOrderByIdempotencyKey returns the order a customer already placed with this key, if any.
func (s *DB) FindOrderByIdempotencyKey(ctx context.Context, customerID uuid.UUID, key string) (*uuid.UUID, error) {
	var id uuid.UUID
	err := s.pool.QueryRow(ctx, findOrderByIdempotencyKeySQL, customerID, key).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return &id, nil
}

// GetCustomerAndReplayedOrder reads the customer and, when the request carries an idempotency key, the order
// already placed with that key. Both in one statement: one pooled connection and one round trip. Either can be
// missing without the other.
func (s *DB) GetCustomerAndReplayedOrder(ctx context.Context, customerID uuid.UUID, idempotencyKey *string) (*orddomain.Customer, *uuid.UUID, error) {
	const sql = `
		SELECT c.id, c.email, c.first_name, c.last_name, c.created_at_utc,
		       (SELECT o.id FROM orders.orders o
		        WHERE o.customer_id = $1 AND o.idempotency_key = $2) AS replayed_order_id
		FROM (SELECT $1::uuid AS id) AS requested
		LEFT JOIN orders.customers c ON c.id = requested.id`

	var id, replayed *uuid.UUID
	var email, firstName, lastName *string
	var createdAtUTC *time.Time
	err := s.pool.QueryRow(ctx, sql, customerID, idempotencyKey).Scan(&id, &email, &firstName, &lastName, &createdAtUTC, &replayed)
	if err != nil {
		return nil, nil, err
	}
	if id == nil {
		return nil, replayed, nil
	}
	return &orddomain.Customer{ID: *id, Email: *email, FirstName: *firstName, LastName: *lastName, CreatedAtUTC: *createdAtUTC}, replayed, nil
}

// IsIdempotencyKeyConflict reports whether err is the unique violation of (customer_id, idempotency_key).
func IsIdempotencyKeyConflict(err error) bool {
	var pgErr *pgconn.PgError
	return errors.As(err, &pgErr) && pgErr.Code == "23505" && pgErr.ConstraintName == "ix_orders_customer_id_idempotency_key"
}

// UpsertCustomer projects a Users event into orders.customers. The newest profile wins: an event older than the
// one already applied changes nothing, so the events may be handled in any order.
func (s *DB) UpsertCustomer(ctx context.Context, c *orddomain.Customer, profileUpdatedAtUTC time.Time) error {
	return common.RunInTx(ctx, s.pool, func(ctx context.Context, tx pgx.Tx, _ func(func())) error {
		const sql = `
			INSERT INTO orders.customers AS c (id, email, first_name, last_name, created_at_utc, profile_updated_at_utc)
			VALUES ($1, $2, $3, $4, $5, $6)
			ON CONFLICT (id) DO UPDATE
			SET email = EXCLUDED.email, first_name = EXCLUDED.first_name, last_name = EXCLUDED.last_name,
			    profile_updated_at_utc = EXCLUDED.profile_updated_at_utc
			WHERE c.profile_updated_at_utc IS NULL OR c.profile_updated_at_utc <= EXCLUDED.profile_updated_at_utc`
		_, err := tx.Exec(ctx, sql, c.ID, c.Email, c.FirstName, c.LastName, c.CreatedAtUTC, profileUpdatedAtUTC.UTC())
		return err
	})
}

func (s *DB) GetOrder(ctx context.Context, id uuid.UUID) (*orddomain.Order, error) {
	const sql = `
		SELECT id, order_number, customer_id, customer_name, customer_email,
		       shipping_street, shipping_city, shipping_country, shipping_postal_code,
		       currency, total_amount, status, carrier, tracking_code,
		       rejection_reason, cancellation_reason, idempotency_key, fulfilment_started_at_utc,
		       created_at_utc, updated_at_utc
		FROM orders.orders
		WHERE id = $1`

	var o orddomain.Order
	var statusStr string
	var err error
	if tx, _, ok := common.AmbientTx(ctx); ok {
		err = tx.QueryRow(ctx, sql+" FOR UPDATE", id).Scan(
			&o.ID, &o.OrderNumber, &o.CustomerID, &o.CustomerName, &o.CustomerEmail,
			&o.ShippingStreet, &o.ShippingCity, &o.ShippingCountry, &o.ShippingPostalCode,
			&o.Currency, &o.TotalAmount, &statusStr, &o.Carrier, &o.TrackingCode,
			&o.RejectionReason, &o.CancellationReason, &o.IdempotencyKey, &o.FulfilmentStartedAtUTC,
			&o.CreatedAtUTC, &o.UpdatedAtUTC,
		)
	} else {
		err = s.pool.QueryRow(ctx, sql, id).Scan(
			&o.ID, &o.OrderNumber, &o.CustomerID, &o.CustomerName, &o.CustomerEmail,
			&o.ShippingStreet, &o.ShippingCity, &o.ShippingCountry, &o.ShippingPostalCode,
			&o.Currency, &o.TotalAmount, &statusStr, &o.Carrier, &o.TrackingCode,
			&o.RejectionReason, &o.CancellationReason, &o.IdempotencyKey, &o.FulfilmentStartedAtUTC,
			&o.CreatedAtUTC, &o.UpdatedAtUTC,
		)
	}
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	o.Status = orddomain.OrderStatus(statusStr)
	return &o, nil
}

// numericText is the amount as PostgreSQL reads a numeric, the form Money writes for a single parameter.
func numericText(m domain.Money) string {
	v, _ := m.Value()
	return v.(string)
}

// InsertOrderWithOptionalCustomer writes the order with its lines in one statement and its outbox events in the
// same batch: one round trip whatever the size of the order.
func (s *DB) InsertOrderWithOptionalCustomer(ctx context.Context, newCustomer *orddomain.Customer, order *orddomain.Order) error {
	return common.RunInTx(ctx, s.pool, func(ctx context.Context, tx pgx.Tx, afterCommit func(func())) error {
		batch := &pgx.Batch{}
		if newCustomer != nil {
			const custSQL = `
				INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc)
				VALUES ($1, $2, $3, $4, $5)
				ON CONFLICT (id) DO NOTHING`
			batch.Queue(custSQL, newCustomer.ID, newCustomer.Email, newCustomer.FirstName, newCustomer.LastName, newCustomer.CreatedAtUTC)
		}

		// The foreign key of the lines is checked when the statement ends, so both rows are there by then.
		const orderSQL = `
			WITH new_order AS (
				INSERT INTO orders.orders (
					id, order_number, customer_id, customer_name, customer_email,
					shipping_street, shipping_city, shipping_country, shipping_postal_code,
					currency, total_amount, status, carrier, tracking_code,
					rejection_reason, cancellation_reason, idempotency_key, created_at_utc, updated_at_utc
				) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16, $17, $18, $19)
			)
			INSERT INTO orders.order_items (
				id, order_id, product_id, sku, product_name, quantity, unit_price, line_total
			)
			SELECT unnest($20::uuid[]), $1, unnest($21::uuid[]), unnest($22::text[]),
			       unnest($23::text[]), unnest($24::int4[]), unnest($25::text[])::numeric, unnest($26::text[])::numeric`
		n := len(order.Items)
		itemIDs, productIDs := make([]uuid.UUID, n), make([]uuid.UUID, n)
		skus, productNames := make([]string, n), make([]string, n)
		quantities := make([]int32, n)
		unitPrices, lineTotals := make([]string, n), make([]string, n)
		for i, it := range order.Items {
			itemIDs[i], productIDs[i] = it.ID, it.ProductID
			skus[i], productNames[i] = it.SKU, it.ProductName
			quantities[i] = int32(it.Quantity)
			unitPrices[i], lineTotals[i] = numericText(it.UnitPrice), numericText(it.LineTotal)
		}
		batch.Queue(
			orderSQL,
			order.ID, order.OrderNumber, order.CustomerID, order.CustomerName, order.CustomerEmail,
			order.ShippingStreet, order.ShippingCity, order.ShippingCountry, order.ShippingPostalCode,
			order.Currency, order.TotalAmount, string(order.Status), order.Carrier, order.TrackingCode,
			order.RejectionReason, order.CancellationReason, order.IdempotencyKey, order.CreatedAtUTC, order.UpdatedAtUTC,
			itemIDs, productIDs, skus, productNames, quantities, unitPrices, lineTotals,
		)

		events := order.DomainEvents()
		if err := outbox.QueueEvents(ctx, batch, SchemaName, events); err != nil {
			return err
		}
		if err := tx.SendBatch(ctx, batch).Close(); err != nil {
			return err
		}
		order.ClearDomainEvents()
		if len(events) > 0 {
			afterCommit(func() { s.signal.Notify() })
		}
		return nil
	})
}

// SaveOrder writes the order and its outbox events as one batch (one round trip).
func (s *DB) SaveOrder(ctx context.Context, order *orddomain.Order) error {
	return common.RunInTx(ctx, s.pool, func(ctx context.Context, tx pgx.Tx, afterCommit func(func())) error {
		const sql = `
			UPDATE orders.orders
			SET status = $2,
			    carrier = $3,
			    tracking_code = $4,
			    rejection_reason = $5,
			    cancellation_reason = $6,
			    fulfilment_started_at_utc = $7,
			    updated_at_utc = $8
			WHERE id = $1`
		batch := &pgx.Batch{}
		batch.Queue(
			sql,
			order.ID,
			string(order.Status),
			order.Carrier,
			order.TrackingCode,
			order.RejectionReason,
			order.CancellationReason,
			order.FulfilmentStartedAtUTC,
			order.UpdatedAtUTC,
		)

		events := order.DomainEvents()
		if err := outbox.QueueEvents(ctx, batch, SchemaName, events); err != nil {
			return err
		}
		if err := tx.SendBatch(ctx, batch).Close(); err != nil {
			return err
		}
		order.ClearDomainEvents()
		if len(events) > 0 {
			afterCommit(func() { s.signal.Notify() })
		}
		return nil
	})
}
