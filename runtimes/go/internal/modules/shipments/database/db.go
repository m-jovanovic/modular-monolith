package database

import (
	"context"
	"errors"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

// DB is the shipments module database: aggregate persistence, outbox writes and saga locks.
type DB struct {
	pool   *pgxpool.Pool
	signal *infrastructure.OutboxSignal
}

func NewDB(pool *pgxpool.Pool, signal *infrastructure.OutboxSignal) *DB {
	return &DB{pool: pool, signal: signal}
}

func (s *DB) GetShipment(ctx context.Context, id uuid.UUID) (*shpdomain.Shipment, error) {
	const sql = `
		SELECT id, shipment_number, order_id, order_number, recipient_name,
		       shipping_street, shipping_city, shipping_country, shipping_postal_code,
		       status, carrier, tracking_code, created_at_utc, updated_at_utc,
		       dispatched_at_utc, delivered_at_utc
		FROM shipments.shipments
		WHERE id = $1`
	return s.loadShipment(ctx, sql, id)
}

func (s *DB) GetShipmentByOrder(ctx context.Context, orderID uuid.UUID) (*shpdomain.Shipment, error) {
	const sql = `
		SELECT id, shipment_number, order_id, order_number, recipient_name,
		       shipping_street, shipping_city, shipping_country, shipping_postal_code,
		       status, carrier, tracking_code, created_at_utc, updated_at_utc,
		       dispatched_at_utc, delivered_at_utc
		FROM shipments.shipments
		WHERE order_id = $1`
	return s.loadShipment(ctx, sql, orderID)
}

func (s *DB) loadShipment(ctx context.Context, query string, arg any) (*shpdomain.Shipment, error) {
	var sh shpdomain.Shipment
	var statusStr string
	var err error
	if tx, _, ok := infrastructure.AmbientTx(ctx); ok {
		err = tx.QueryRow(ctx, query+" FOR UPDATE", arg).Scan(
			&sh.ID, &sh.ShipmentNumber, &sh.OrderID, &sh.OrderNumber, &sh.RecipientName,
			&sh.ShippingStreet, &sh.ShippingCity, &sh.ShippingCountry, &sh.ShippingPostalCode,
			&statusStr, &sh.Carrier, &sh.TrackingCode, &sh.CreatedAtUTC, &sh.UpdatedAtUTC,
			&sh.DispatchedAtUTC, &sh.DeliveredAtUTC,
		)
	} else {
		err = s.pool.QueryRow(ctx, query, arg).Scan(
			&sh.ID, &sh.ShipmentNumber, &sh.OrderID, &sh.OrderNumber, &sh.RecipientName,
			&sh.ShippingStreet, &sh.ShippingCity, &sh.ShippingCountry, &sh.ShippingPostalCode,
			&statusStr, &sh.Carrier, &sh.TrackingCode, &sh.CreatedAtUTC, &sh.UpdatedAtUTC,
			&sh.DispatchedAtUTC, &sh.DeliveredAtUTC,
		)
	}
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	sh.Status = shpdomain.ShipmentStatus(statusStr)
	return &sh, nil
}

func (s *DB) InsertShipment(ctx context.Context, sh *shpdomain.Shipment) error {
	return infrastructure.RunInTx(ctx, s.pool, func(ctx context.Context, tx pgx.Tx, afterCommit func(func())) error {
		const sql = `
			INSERT INTO shipments.shipments (
				id, shipment_number, order_id, order_number, recipient_name,
				shipping_street, shipping_city, shipping_country, shipping_postal_code,
				status, carrier, tracking_code, created_at_utc, updated_at_utc,
				dispatched_at_utc, delivered_at_utc, customer_id
			) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16, $17)
			ON CONFLICT (order_id) DO NOTHING`
		tag, err := tx.Exec(
			ctx,
			sql,
			sh.ID, sh.ShipmentNumber, sh.OrderID, sh.OrderNumber, sh.RecipientName,
			sh.ShippingStreet, sh.ShippingCity, sh.ShippingCountry, sh.ShippingPostalCode,
			string(sh.Status), sh.Carrier, sh.TrackingCode, sh.CreatedAtUTC, sh.UpdatedAtUTC,
			sh.DispatchedAtUTC, sh.DeliveredAtUTC, sh.CustomerID,
		)
		if err != nil {
			return err
		}
		if tag.RowsAffected() == 0 {
			return nil
		}

		const itemSQL = `
			INSERT INTO shipments.shipment_items (id, shipment_id, product_id, sku, product_name, quantity)
			VALUES ($1, $2, $3, $4, $5, $6)`
		for _, it := range sh.Items {
			if _, err := tx.Exec(ctx, itemSQL, it.ID, it.ShipmentID, it.ProductID, it.SKU, it.ProductName, it.Quantity); err != nil {
				return err
			}
		}

		events := sh.DomainEvents()
		if err := infrastructure.InsertOutboxEvents(ctx, tx, OutboxQueries.InsertMessageSQL, events); err != nil {
			return err
		}
		sh.ClearDomainEvents()
		if len(events) > 0 {
			afterCommit(func() { s.signal.Notify() })
		}
		return nil
	})
}

func (s *DB) SaveShipment(ctx context.Context, sh *shpdomain.Shipment) error {
	return infrastructure.RunInTx(ctx, s.pool, func(ctx context.Context, tx pgx.Tx, afterCommit func(func())) error {
		const sql = `
			UPDATE shipments.shipments
			SET status = $2,
			    carrier = $3,
			    tracking_code = $4,
			    updated_at_utc = $5,
			    dispatched_at_utc = $6,
			    delivered_at_utc = $7
			WHERE id = $1`
		if _, err := tx.Exec(
			ctx,
			sql,
			sh.ID, string(sh.Status), sh.Carrier, sh.TrackingCode,
			sh.UpdatedAtUTC, sh.DispatchedAtUTC, sh.DeliveredAtUTC,
		); err != nil {
			return err
		}

		events := sh.DomainEvents()
		if err := infrastructure.InsertOutboxEvents(ctx, tx, OutboxQueries.InsertMessageSQL, events); err != nil {
			return err
		}
		sh.ClearDomainEvents()
		if len(events) > 0 {
			afterCommit(func() { s.signal.Notify() })
		}
		return nil
	})
}

// LockOrder serializes inbox handlers for the same order inside the ambient transaction.
func LockOrder(ctx context.Context, tx pgx.Tx, orderID uuid.UUID) error {
	_, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock(hashtextextended($1::uuid::text, 0))", orderID)
	return err
}

// WasOrderCancelled reports whether an order-cancelled event was already recorded for the order.
func WasOrderCancelled(ctx context.Context, tx pgx.Tx, orderID uuid.UUID) (bool, error) {
	var cancelled bool
	err := tx.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM shipments.cancelled_orders WHERE order_id = $1)", orderID).Scan(&cancelled)
	return cancelled, err
}

// RecordCancellation remembers a cancelled order so a late stock reservation never creates a shipment.
func RecordCancellation(ctx context.Context, tx pgx.Tx, orderID uuid.UUID) error {
	_, err := tx.Exec(ctx, "INSERT INTO shipments.cancelled_orders (order_id) VALUES ($1) ON CONFLICT DO NOTHING", orderID)
	return err
}
