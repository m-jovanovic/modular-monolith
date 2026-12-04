package orders

import (
	"context"
	"errors"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	ordapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application"
)

func (s *Store) QueryOrderByID(ctx context.Context, id uuid.UUID) (*ordapp.OrderResponse, error) {
	const headSQL = `
		SELECT o.id, o.order_number, o.customer_id, o.customer_name, o.customer_email,
		       o.shipping_street, o.shipping_city, o.shipping_country, o.shipping_postal_code,
		       o.currency, o.total_amount::float8, o.status, o.carrier, o.tracking_code,
		       o.rejection_reason, o.cancellation_reason, o.created_at_utc, o.updated_at_utc
		FROM orders.orders o
		WHERE o.id = $1`

	var oid, cid uuid.UUID
	var r ordapp.OrderResponse
	var createdAt, updatedAt time.Time
	err := s.pool.QueryRow(ctx, headSQL, id).Scan(
		&oid, &r.OrderNumber, &cid, &r.CustomerName, &r.CustomerEmail,
		&r.ShippingStreet, &r.ShippingCity, &r.ShippingCountry, &r.ShippingPostalCode,
		&r.Currency, &r.TotalAmount, &r.Status, &r.Carrier, &r.TrackingCode,
		&r.RejectionReason, &r.CancellationReason, &createdAt, &updatedAt,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	r.ID = oid.String()
	r.CustomerID = cid.String()
	r.TotalAmount = domain.RoundMoney(r.TotalAmount)
	r.CreatedAtUTC = domain.FormatUTC(createdAt)
	r.UpdatedAtUTC = domain.FormatUTC(updatedAt)

	const itemsSQL = `
		SELECT oi.id, oi.product_id, oi.sku, oi.product_name, oi.quantity, oi.unit_price::float8, oi.line_total::float8
		FROM orders.order_items oi
		WHERE oi.order_id = $1
		ORDER BY oi.sku ASC`

	rows, err := s.pool.Query(ctx, itemsSQL, id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	items := make([]ordapp.OrderItemResponse, 0)
	for rows.Next() {
		var iid, pid uuid.UUID
		var it ordapp.OrderItemResponse
		if err := rows.Scan(&iid, &pid, &it.SKU, &it.ProductName, &it.Quantity, &it.UnitPrice, &it.LineTotal); err != nil {
			return nil, err
		}
		it.ID = iid.String()
		it.ProductID = pid.String()
		it.UnitPrice = domain.RoundMoney(it.UnitPrice)
		it.LineTotal = domain.RoundMoney(it.LineTotal)
		items = append(items, it)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	r.Items = items
	return &r, nil
}

func (s *Store) QueryOrders(ctx context.Context, customerID *uuid.UUID, status string, page, pageSize int) (application.PagedList[ordapp.OrderResponse], error) {
	var statusPtr *string
	if strings.TrimSpace(status) != "" {
		st := strings.TrimSpace(status)
		statusPtr = &st
	}
	offset := (page - 1) * pageSize

	const countSQL = `
		SELECT COUNT(*)::int
		FROM orders.orders o
		WHERE ($1::uuid IS NULL OR o.customer_id = $1)
		  AND ($2::text IS NULL OR o.status = $2)`
	var totalCount int
	if err := s.pool.QueryRow(ctx, countSQL, customerID, statusPtr).Scan(&totalCount); err != nil {
		return application.PagedList[ordapp.OrderResponse]{}, err
	}
	if totalCount == 0 {
		return application.NewPagedList(make([]ordapp.OrderResponse, 0), page, pageSize, 0), nil
	}

	const headsSQL = `
		SELECT o.id, o.order_number, o.customer_id, o.customer_name, o.customer_email,
		       o.shipping_street, o.shipping_city, o.shipping_country, o.shipping_postal_code,
		       o.currency, o.total_amount::float8, o.status, o.carrier, o.tracking_code,
		       o.rejection_reason, o.cancellation_reason, o.created_at_utc, o.updated_at_utc
		FROM orders.orders o
		WHERE ($1::uuid IS NULL OR o.customer_id = $1)
		  AND ($2::text IS NULL OR o.status = $2)
		ORDER BY o.created_at_utc DESC
		LIMIT $3 OFFSET $4`

	rows, err := s.pool.Query(ctx, headsSQL, customerID, statusPtr, pageSize, offset)
	if err != nil {
		return application.PagedList[ordapp.OrderResponse]{}, err
	}
	defer rows.Close()

	heads := make([]ordapp.OrderResponse, 0)
	orderIDs := make([]uuid.UUID, 0)
	idxByID := make(map[uuid.UUID]int)

	for rows.Next() {
		var oid, cid uuid.UUID
		var r ordapp.OrderResponse
		var createdAt, updatedAt time.Time
		if err := rows.Scan(
			&oid, &r.OrderNumber, &cid, &r.CustomerName, &r.CustomerEmail,
			&r.ShippingStreet, &r.ShippingCity, &r.ShippingCountry, &r.ShippingPostalCode,
			&r.Currency, &r.TotalAmount, &r.Status, &r.Carrier, &r.TrackingCode,
			&r.RejectionReason, &r.CancellationReason, &createdAt, &updatedAt,
		); err != nil {
			return application.PagedList[ordapp.OrderResponse]{}, err
		}
		r.ID = oid.String()
		r.CustomerID = cid.String()
		r.TotalAmount = domain.RoundMoney(r.TotalAmount)
		r.CreatedAtUTC = domain.FormatUTC(createdAt)
		r.UpdatedAtUTC = domain.FormatUTC(updatedAt)
		r.Items = make([]ordapp.OrderItemResponse, 0)

		idxByID[oid] = len(heads)
		orderIDs = append(orderIDs, oid)
		heads = append(heads, r)
	}
	if err := rows.Err(); err != nil {
		return application.PagedList[ordapp.OrderResponse]{}, err
	}
	if len(heads) == 0 {
		return application.NewPagedList(heads, page, pageSize, totalCount), nil
	}

	const itemsSQL = `
		SELECT oi.order_id, oi.id, oi.product_id, oi.sku, oi.product_name, oi.quantity, oi.unit_price::float8, oi.line_total::float8
		FROM orders.order_items oi
		WHERE oi.order_id = ANY($1)
		ORDER BY oi.sku ASC`

	iRows, err := s.pool.Query(ctx, itemsSQL, orderIDs)
	if err != nil {
		return application.PagedList[ordapp.OrderResponse]{}, err
	}
	defer iRows.Close()

	for iRows.Next() {
		var oid, iid, pid uuid.UUID
		var it ordapp.OrderItemResponse
		if err := iRows.Scan(&oid, &iid, &pid, &it.SKU, &it.ProductName, &it.Quantity, &it.UnitPrice, &it.LineTotal); err != nil {
			return application.PagedList[ordapp.OrderResponse]{}, err
		}
		it.ID = iid.String()
		it.ProductID = pid.String()
		it.UnitPrice = domain.RoundMoney(it.UnitPrice)
		it.LineTotal = domain.RoundMoney(it.LineTotal)
		if idx, ok := idxByID[oid]; ok {
			heads[idx].Items = append(heads[idx].Items, it)
		}
	}
	if err := iRows.Err(); err != nil {
		return application.PagedList[ordapp.OrderResponse]{}, err
	}
	return application.NewPagedList(heads, page, pageSize, totalCount), nil
}

func (s *Store) QueryOrdersOverview(ctx context.Context, customerID *uuid.UUID) (ordapp.OrdersOverviewResponse, error) {
	const sql = `
		SELECT
			COUNT(*)::int,
			COUNT(*) FILTER (WHERE status = 'PendingStock')::int,
			COUNT(*) FILTER (WHERE status = 'Confirmed')::int,
			COUNT(*) FILTER (WHERE status = 'Shipped')::int,
			COUNT(*) FILTER (WHERE status = 'Delivered')::int,
			COUNT(*) FILTER (WHERE status IN ('StockRejected', 'Cancelled'))::int,
			COALESCE(SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')), 0)::float8
		FROM orders.orders WHERE ($1::uuid IS NULL OR customer_id = $1)`
	var ov ordapp.OrdersOverviewResponse
	if err := s.pool.QueryRow(ctx, sql, customerID).Scan(
		&ov.TotalOrders,
		&ov.PendingStockCount,
		&ov.ConfirmedCount,
		&ov.ShippedCount,
		&ov.DeliveredCount,
		&ov.RejectedOrCancelledCount,
		&ov.ConfirmedRevenue,
	); err != nil {
		return ordapp.OrdersOverviewResponse{}, err
	}
	ov.ConfirmedRevenue = domain.RoundMoney(ov.ConfirmedRevenue)
	return ov, nil
}
