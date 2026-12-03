package infrastructure

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/publicapi"
	invie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/integrationevents"
	ordapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
	ordpres "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/presentation"
	shpie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/integrationevents"
	usersie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/integrationevents"
)

const SchemaName = "orders"

var ordersOutboxQueries = infrastructure.OutboxSQL{
	InsertMessageSQL: `
		INSERT INTO orders.outbox_messages (id, type, content, trace_parent, occurred_on_utc, processed_on_utc, error)
		VALUES ($1, $2, $3, $4, $5, NULL, NULL)`,
	FetchPendingSQL: `
		SELECT id, type, content, trace_parent
		FROM orders.outbox_messages
		WHERE processed_on_utc IS NULL
		ORDER BY occurred_on_utc ASC
		LIMIT $1
		FOR UPDATE SKIP LOCKED`,
	FetchConsumersSQL: `
		SELECT name
		FROM orders.outbox_message_consumers
		WHERE outbox_message_id = $1`,
	InsertConsumerSQL: `
		INSERT INTO orders.outbox_message_consumers (outbox_message_id, name)
		VALUES ($1, $2)
		ON CONFLICT DO NOTHING`,
	MarkProcessedSQL: `
		UPDATE orders.outbox_messages
		SET processed_on_utc = $1, error = $2
		WHERE id = $3`,
	CountUnprocessedSQL: `
		SELECT COUNT(*)
		FROM orders.outbox_messages
		WHERE processed_on_utc IS NULL`,
}

var ordersInboxQueries = infrastructure.InboxSQL{
	CheckConsumerExistsSQL: `
		SELECT EXISTS (
			SELECT 1
			FROM orders.inbox_message_consumers
			WHERE inbox_message_id = $1 AND name = $2
		)`,
	InsertInboxMessageSQL: `
		INSERT INTO orders.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc)
		VALUES ($1, $2, $3, $4, $5)
		ON CONFLICT (id) DO NOTHING`,
	InsertInboxConsumerSQL: `
		INSERT INTO orders.inbox_message_consumers (inbox_message_id, name)
		VALUES ($1, $2)`,
}

const ordersMigrationDDL = `
CREATE SCHEMA IF NOT EXISTS orders;

CREATE TABLE IF NOT EXISTS orders.schema_migrations (
    version varchar(150) PRIMARY KEY,
    applied_at_utc timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS orders.outbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    trace_parent varchar(128) NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NULL,
    error varchar(2000) NULL
);
CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
    ON orders.outbox_messages (processed_on_utc, occurred_on_utc);

CREATE TABLE IF NOT EXISTS orders.outbox_message_consumers (
    outbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (outbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS orders.inbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS orders.inbox_message_consumers (
    inbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (inbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS orders.customers (
    id uuid PRIMARY KEY,
    email varchar(256) NOT NULL,
    first_name varchar(100) NOT NULL,
    last_name varchar(100) NOT NULL,
    created_at_utc timestamptz NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_customers_email ON orders.customers (email);

CREATE TABLE IF NOT EXISTS orders.orders (
    id uuid PRIMARY KEY,
    order_number varchar(40) NOT NULL,
    customer_id uuid NOT NULL,
    customer_name varchar(200) NOT NULL,
    customer_email varchar(256) NOT NULL,
    shipping_street varchar(250) NOT NULL,
    shipping_city varchar(100) NOT NULL,
    shipping_country varchar(100) NOT NULL,
    shipping_postal_code varchar(30) NOT NULL,
    currency varchar(3) NOT NULL,
    total_amount numeric(18,2) NOT NULL,
    status varchar(30) NOT NULL,
    carrier varchar(80) NULL,
    tracking_code varchar(80) NULL,
    rejection_reason varchar(1000) NULL,
    cancellation_reason varchar(500) NULL,
    created_at_utc timestamptz NOT NULL,
    updated_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_orders_order_number ON orders.orders (order_number);
CREATE INDEX IF NOT EXISTS ix_orders_customer_id_created_at_utc ON orders.orders (customer_id, created_at_utc);
CREATE INDEX IF NOT EXISTS ix_orders_status ON orders.orders (status);

CREATE TABLE IF NOT EXISTS orders.order_items (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES orders.orders(id) ON DELETE CASCADE,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    product_name varchar(200) NOT NULL,
    quantity integer NOT NULL,
    unit_price numeric(18,2) NOT NULL,
    line_total numeric(18,2) NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_order_items_order_id ON orders.order_items (order_id);

INSERT INTO orders.schema_migrations (version)
VALUES ('20261202105303_InitialCreate')
ON CONFLICT DO NOTHING;
`

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	_, err := pool.Exec(ctx, ordersMigrationDDL)
	return err
}

type postgresStore struct {
	pool   *pgxpool.Pool
	signal *infrastructure.OutboxSignal
}

func (s *postgresStore) GetCustomerByID(ctx context.Context, id uuid.UUID) (*orddomain.Customer, error) {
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

func (s *postgresStore) UpsertCustomer(ctx context.Context, c *orddomain.Customer) error {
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

func (s *postgresStore) GetOrderByID(ctx context.Context, id uuid.UUID) (*orddomain.Order, error) {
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
		err = tx.QueryRow(ctx, sql + " FOR UPDATE", id).Scan(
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

func (s *postgresStore) InsertOrderWithOptionalCustomer(ctx context.Context, newCustomer *orddomain.Customer, order *orddomain.Order) error {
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
		if err := infrastructure.InsertOutboxEvents(ctx, tx, ordersOutboxQueries.InsertMessageSQL, events); err != nil {
			return err
		}
		order.ClearDomainEvents()
		if len(events) > 0 {
			afterCommit(func() { s.signal.Notify() })
		}
		return nil
	})
}

func (s *postgresStore) SaveOrder(ctx context.Context, order *orddomain.Order) error {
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
		if err := infrastructure.InsertOutboxEvents(ctx, tx, ordersOutboxQueries.InsertMessageSQL, events); err != nil {
			return err
		}
		order.ClearDomainEvents()
		if len(events) > 0 {
			afterCommit(func() { s.signal.Notify() })
		}
		return nil
	})
}

func (s *postgresStore) QueryOrderByID(ctx context.Context, id uuid.UUID) (*ordapp.OrderResponse, error) {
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

func (s *postgresStore) QueryOrders(ctx context.Context, customerID *uuid.UUID, status string, page, pageSize int) (application.PagedList[ordapp.OrderResponse], error) {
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

func (s *postgresStore) QueryOrdersOverview(ctx context.Context) (ordapp.OrdersOverviewResponse, error) {
	const sql = `
		SELECT
			COUNT(*)::int,
			COUNT(*) FILTER (WHERE status = 'PendingStock')::int,
			COUNT(*) FILTER (WHERE status = 'Confirmed')::int,
			COUNT(*) FILTER (WHERE status = 'Shipped')::int,
			COUNT(*) FILTER (WHERE status = 'Delivered')::int,
			COUNT(*) FILTER (WHERE status IN ('StockRejected', 'Cancelled'))::int,
			COALESCE(SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')), 0)::float8
		FROM orders.orders`
	var ov ordapp.OrdersOverviewResponse
	if err := s.pool.QueryRow(ctx, sql).Scan(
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

type Module struct {
	Service   *ordapp.Service
	Endpoints *ordpres.Endpoints
	Outbox    *infrastructure.OutboxProcessor
}

func NewModule(
	pool *pgxpool.Pool,
	catalogAPI publicapi.CatalogPublicAPI,
	clock application.Clock,
	eventBus application.EventBus,
	registry *eventbus.TopicSubscriptionRegistry,
	guard *presentation.Guard,
	tracer application.SpanRecorder,
) *Module {
	signal := infrastructure.NewOutboxSignal()
	store := &postgresStore{pool: pool, signal: signal}
	svc := ordapp.NewService(store, catalogAPI, clock, eventBus)
	endpoints := ordpres.NewEndpoints(svc, guard)

	dispatchers := map[string][]infrastructure.DomainEventDispatcher{
		orddomain.EventTypeOrderPlaced: {
			{
				HandlerName: "OrderPlacedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt orddomain.OrderPlacedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleOrderPlacedDomainEvent(ctx, evt)
				},
			},
		},
		orddomain.EventTypeOrderCancelled: {
			{
				HandlerName: "OrderCancelledDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt orddomain.OrderCancelledDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleOrderCancelledDomainEvent(ctx, evt)
				},
			},
		},
	}

	registry.Subscribe(
		usersie.EventNameUserRegistered,
		"orders.user-registered",
		"UserRegisteredIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(usersie.UserRegisteredIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, ordersInboxQueries, "orders.user-registered", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnUserRegistered(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		usersie.EventNameUserProfileUpdated,
		"orders.user-profile-updated",
		"UserProfileUpdatedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(usersie.UserProfileUpdatedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, ordersInboxQueries, "orders.user-profile-updated", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnUserProfileUpdated(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		invie.EventNameOrderStockReserved,
		"orders.order-stock-reserved",
		"OrderStockReservedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(invie.OrderStockReservedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, ordersInboxQueries, "orders.order-stock-reserved", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnOrderStockReserved(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		invie.EventNameOrderStockRejected,
		"orders.order-stock-rejected",
		"OrderStockRejectedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(invie.OrderStockRejectedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, ordersInboxQueries, "orders.order-stock-rejected", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnOrderStockRejected(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		shpie.EventNameShipmentDispatched,
		"orders.shipment-dispatched",
		"ShipmentDispatchedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(shpie.ShipmentDispatchedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, ordersInboxQueries, "orders.shipment-dispatched", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnShipmentDispatched(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		shpie.EventNameShipmentDelivered,
		"orders.shipment-delivered",
		"ShipmentDeliveredIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(shpie.ShipmentDeliveredIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, ordersInboxQueries, "orders.shipment-delivered", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnShipmentDelivered(txCtx, typed)
			})
		},
	)

	outbox := infrastructure.NewOutboxProcessor("Orders", pool, ordersOutboxQueries, signal, dispatchers, tracer)
	return &Module{
		Service:   svc,
		Endpoints: endpoints,
		Outbox:    outbox,
	}
}
