package inventory

import (
	"context"
	"errors"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
)

func (s *Store) QueryStockItems(ctx context.Context, lowStockOnly bool) ([]invapp.StockItemResponse, error) {
	const sql = `
		SELECT s.id, s.product_id, s.sku, s.product_name, s.quantity_on_hand, s.quantity_reserved,
		       (s.quantity_on_hand - s.quantity_reserved), s.reorder_threshold,
		       ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued),
		       s.is_discontinued, s.updated_at_utc
		FROM inventory.stock_items s
		WHERE (NOT $1 OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))
		ORDER BY s.sku ASC`

	rows, err := s.pool.Query(ctx, sql, lowStockOnly)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	items := make([]invapp.StockItemResponse, 0)
	for rows.Next() {
		var id, pid uuid.UUID
		var r invapp.StockItemResponse
		var updatedAt time.Time
		if err := rows.Scan(
			&id, &pid, &r.SKU, &r.ProductName, &r.QuantityOnHand, &r.QuantityReserved,
			&r.AvailableQuantity, &r.ReorderThreshold, &r.IsLowStock, &r.IsDiscontinued, &updatedAt,
		); err != nil {
			return nil, err
		}
		r.ID = id.String()
		r.ProductID = pid.String()
		r.UpdatedAtUTC = domain.FormatUTC(updatedAt)
		items = append(items, r)
	}
	return items, rows.Err()
}

func (s *Store) QueryStockByProductID(ctx context.Context, productID uuid.UUID) (*invapp.StockItemResponse, error) {
	const sql = `
		SELECT s.id, s.product_id, s.sku, s.product_name, s.quantity_on_hand, s.quantity_reserved,
		       (s.quantity_on_hand - s.quantity_reserved), s.reorder_threshold,
		       ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued),
		       s.is_discontinued, s.updated_at_utc
		FROM inventory.stock_items s
		WHERE s.product_id = $1`

	var id, pid uuid.UUID
	var r invapp.StockItemResponse
	var updatedAt time.Time
	err := s.pool.QueryRow(ctx, sql, productID).Scan(
		&id, &pid, &r.SKU, &r.ProductName, &r.QuantityOnHand, &r.QuantityReserved,
		&r.AvailableQuantity, &r.ReorderThreshold, &r.IsLowStock, &r.IsDiscontinued, &updatedAt,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	r.ID = id.String()
	r.ProductID = pid.String()
	r.UpdatedAtUTC = domain.FormatUTC(updatedAt)
	return &r, nil
}

func (s *Store) QueryStockMovements(ctx context.Context, productID *uuid.UUID, limit int) ([]invapp.StockMovementResponse, error) {
	const sql = `
		SELECT m.id, m.product_id, m.sku, m.movement_type, m.quantity_delta, m.reference, m.occurred_at_utc
		FROM inventory.stock_movements m
		WHERE ($1::uuid IS NULL OR m.product_id = $1)
		ORDER BY m.occurred_at_utc DESC
		LIMIT $2`

	rows, err := s.pool.Query(ctx, sql, productID, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := make([]invapp.StockMovementResponse, 0)
	for rows.Next() {
		var id, pid uuid.UUID
		var r invapp.StockMovementResponse
		var occurredAt time.Time
		if err := rows.Scan(&id, &pid, &r.SKU, &r.MovementType, &r.QuantityDelta, &r.Reference, &occurredAt); err != nil {
			return nil, err
		}
		r.ID = id.String()
		r.ProductID = pid.String()
		r.OccurredAtUTC = domain.FormatUTC(occurredAt)
		out = append(out, r)
	}
	return out, rows.Err()
}
