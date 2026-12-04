package orders

import (
	"context"
	"errors"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/infrastructure/outbox"
)

type Store struct {
	pool   *pgxpool.Pool
	signal *infrastructure.OutboxSignal
}

func NewStore(pool *pgxpool.Pool, signal *infrastructure.OutboxSignal) *Store {
	return &Store{pool: pool, signal: signal}
}

func (s *Store) GetCustomerByID(ctx context.Context, id uuid.UUID) (*orddomain.Customer, error) {
	const sql = `SELECT id, email, first_name, last_name, created_at_utc FROM orders.customers WHERE id = $1`
	var c orddomain.Customer
	var err error
	if tx, _, ok := infrastructure.AmbientTx(ctx); ok {
		err = tx.QueryRow(ctx, sql, id).Scan(&c.ID, &c.Email, &c.FirstName, &c.LastName, &c.CreatedAtUTC)
	} else {
		err = s.pool.QueryRow(ctx, sql, id).Scan(&c.ID, &c.Email, &c.FirstName, &c.LastName, &c.CreatedAtUTC)
	}
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return &c, nil
}

func (s *Store) UpsertCustomer(ctx context.Context, c *orddomain.Customer) error {
	return infrastructure.RunInTx(ctx, s.pool, func(ctx context.Context, tx pgx.Tx, _ func(func())) error {
		const sql = `
			INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc)
			VALUES ($1, $2, $3, $4, $5)
			ON CONFLICT (id) DO UPDATE
			SET email = EXCLUDED.email, first_name = EXCLUDED.first_name, last_name = EXCLUDED.last_name`
		_, err := tx.Exec(ctx, sql, c.ID, c.Email, c.FirstName, c.LastName, c.CreatedAtUTC)
		return err
	})
}

func (s *Store) GetOrderByID(ctx context.Context, id uuid.UUID) (*orddomain.Order, error) {
	const sql = `
		SELECT id, order_number, customer_id, customer_name, customer_email,
		       shipping_street, shipping_city, shipping_country, shipping_postal_code,
		       currency, total_amount::float8, status, carrier, tracking_code,
		       rejection_reason, cancellation_reason, created_at_utc, updated_at_utc
		FROM orders.orders
		WHERE id = $1`

	var o orddomain.Order
	var statusStr string
	var err error
	if tx, _, ok := infrastructure.AmbientTx(ctx); ok {
		err = tx.QueryRow(ctx, sql+" FOR UPDATE", id).Scan(
			&o.ID, &o.OrderNumber, &o.CustomerID, &o.CustomerName, &o.CustomerEmail,
			&o.ShippingStreet, &o.ShippingCity, &o.ShippingCountry, &o.ShippingPostalCode,
			&o.Currency, &o.TotalAmount, &statusStr, &o.Carrier, &o.TrackingCode,
			&o.RejectionReason, &o.CancellationReason, &o.CreatedAtUTC, &o.UpdatedAtUTC,
		)
	} else {
		err = s.pool.QueryRow(ctx, sql, id).Scan(
			&o.ID, &o.OrderNumber, &o.CustomerID, &o.CustomerName, &o.CustomerEmail,
			&o.ShippingStreet, &o.ShippingCity, &o.ShippingCountry, &o.ShippingPostalCode,
			&o.Currency, &o.TotalAmount, &statusStr, &o.Carrier, &o.TrackingCode,
			&o.RejectionReason, &o.CancellationReason, &o.CreatedAtUTC, &o.UpdatedAtUTC,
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

func (s *Store) InsertOrderWithOptionalCustomer(ctx context.Context, newCustomer *orddomain.Customer, order *orddomain.Order) error {
	return infrastructure.RunInTx(ctx, s.pool, func(ctx context.Context, tx pgx.Tx, afterCommit func(func())) error {
		if newCustomer != nil {
			const custSQL = `
				INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc)
				VALUES ($1, $2, $3, $4, $5)
				ON CONFLICT (id) DO NOTHING`
			if _, err := tx.Exec(ctx, custSQL, newCustomer.ID, newCustomer.Email, newCustomer.FirstName, newCustomer.LastName, newCustomer.CreatedAtUTC); err != nil {
				return err
			}
		}

		const orderSQL = `
			INSERT INTO orders.orders (
				id, order_number, customer_id, customer_name, customer_email,
				shipping_street, shipping_city, shipping_country, shipping_postal_code,
				currency, total_amount, status, carrier, tracking_code,
				rejection_reason, cancellation_reason, created_at_utc, updated_at_utc
			) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16, $17, $18)`
		if _, err := tx.Exec(
			ctx,
			orderSQL,
			order.ID, order.OrderNumber, order.CustomerID, order.CustomerName, order.CustomerEmail,
			order.ShippingStreet, order.ShippingCity, order.ShippingCountry, order.ShippingPostalCode,
			order.Currency, order.TotalAmount, string(order.Status), order.Carrier, order.TrackingCode,
			order.RejectionReason, order.CancellationReason, order.CreatedAtUTC, order.UpdatedAtUTC,
		); err != nil {
			return err
		}

		const itemSQL = `
			INSERT INTO orders.order_items (
				id, order_id, product_id, sku, product_name, quantity, unit_price, line_total
			) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)`
		for _, it := range order.Items {
			if _, err := tx.Exec(ctx, itemSQL, it.ID, it.OrderID, it.ProductID, it.SKU, it.ProductName, it.Quantity, it.UnitPrice, it.LineTotal); err != nil {
				return err
			}
		}

		events := order.DomainEvents()
		if err := infrastructure.InsertOutboxEvents(ctx, tx, outbox.Queries.InsertMessageSQL, events); err != nil {
			return err
		}
		order.ClearDomainEvents()
		if len(events) > 0 {
			afterCommit(func() { s.signal.Notify() })
		}
		return nil
	})
}

func (s *Store) SaveOrder(ctx context.Context, order *orddomain.Order) error {
	return infrastructure.RunInTx(ctx, s.pool, func(ctx context.Context, tx pgx.Tx, afterCommit func(func())) error {
		const sql = `
			UPDATE orders.orders
			SET status = $2,
			    carrier = $3,
			    tracking_code = $4,
			    rejection_reason = $5,
			    cancellation_reason = $6,
			    updated_at_utc = $7
			WHERE id = $1`
		if _, err := tx.Exec(
			ctx,
			sql,
			order.ID,
			string(order.Status),
			order.Carrier,
			order.TrackingCode,
			order.RejectionReason,
			order.CancellationReason,
			order.UpdatedAtUTC,
		); err != nil {
			return err
		}

		events := order.DomainEvents()
		if err := infrastructure.InsertOutboxEvents(ctx, tx, outbox.Queries.InsertMessageSQL, events); err != nil {
			return err
		}
		order.ClearDomainEvents()
		if len(events) > 0 {
			afterCommit(func() { s.signal.Notify() })
		}
		return nil
	})
}
