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
	invie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/integrationevents"
	ordie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/integrationevents"
	shpapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
	shppres "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/presentation"
)

const SchemaName = "shipments"

var shipmentsOutboxQueries = infrastructure.OutboxSQL{
	InsertMessageSQL: `
		INSERT INTO shipments.outbox_messages (id, type, content, trace_parent, occurred_on_utc, processed_on_utc, error)
		VALUES ($1, $2, $3, $4, $5, NULL, NULL)`,
	FetchPendingSQL: `
		SELECT id, type, content, trace_parent
		FROM shipments.outbox_messages
		WHERE processed_on_utc IS NULL
		ORDER BY occurred_on_utc ASC
		LIMIT $1
		FOR UPDATE SKIP LOCKED`,
	FetchConsumersSQL: `
		SELECT name
		FROM shipments.outbox_message_consumers
		WHERE outbox_message_id = $1`,
	InsertConsumerSQL: `
		INSERT INTO shipments.outbox_message_consumers (outbox_message_id, name)
		VALUES ($1, $2)
		ON CONFLICT DO NOTHING`,
	MarkProcessedSQL: `
		UPDATE shipments.outbox_messages
		SET processed_on_utc = $1, error = $2
		WHERE id = $3`,
	CountUnprocessedSQL: `
		SELECT COUNT(*)
		FROM shipments.outbox_messages
		WHERE processed_on_utc IS NULL`,
}

var shipmentsInboxQueries = infrastructure.InboxSQL{
	CheckConsumerExistsSQL: `
		SELECT EXISTS (
			SELECT 1
			FROM shipments.inbox_message_consumers
			WHERE inbox_message_id = $1 AND name = $2
		)`,
	InsertInboxMessageSQL: `
		INSERT INTO shipments.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc)
		VALUES ($1, $2, $3, $4, $5)
		ON CONFLICT (id) DO NOTHING`,
	InsertInboxConsumerSQL: `
		INSERT INTO shipments.inbox_message_consumers (inbox_message_id, name)
		VALUES ($1, $2)`,
}

const shipmentsMigrationDDL = `
CREATE SCHEMA IF NOT EXISTS shipments;

CREATE TABLE IF NOT EXISTS shipments.schema_migrations (
    version varchar(150) PRIMARY KEY,
    applied_at_utc timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS shipments.outbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    trace_parent varchar(128) NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NULL,
    error varchar(2000) NULL
);
CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
    ON shipments.outbox_messages (processed_on_utc, occurred_on_utc);

CREATE TABLE IF NOT EXISTS shipments.outbox_message_consumers (
    outbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (outbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS shipments.inbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS shipments.inbox_message_consumers (
    inbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (inbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS shipments.shipments (
    id uuid PRIMARY KEY,
    shipment_number varchar(40) NOT NULL,
    order_id uuid NOT NULL,
    order_number varchar(40) NOT NULL,
    recipient_name varchar(200) NOT NULL,
    shipping_street varchar(250) NOT NULL,
    shipping_city varchar(100) NOT NULL,
    shipping_country varchar(100) NOT NULL,
    shipping_postal_code varchar(30) NOT NULL,
    status varchar(30) NOT NULL,
    carrier varchar(80) NULL,
    tracking_code varchar(80) NULL,
    created_at_utc timestamptz NOT NULL,
    updated_at_utc timestamptz NOT NULL,
    dispatched_at_utc timestamptz NULL,
    delivered_at_utc timestamptz NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_shipments_shipment_number ON shipments.shipments (shipment_number);
CREATE UNIQUE INDEX IF NOT EXISTS ix_shipments_order_id ON shipments.shipments (order_id);
CREATE INDEX IF NOT EXISTS ix_shipments_status ON shipments.shipments (status);

CREATE TABLE IF NOT EXISTS shipments.shipment_items (
    id uuid PRIMARY KEY,
    shipment_id uuid NOT NULL REFERENCES shipments.shipments(id) ON DELETE CASCADE,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    product_name varchar(200) NOT NULL,
    quantity integer NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_shipment_items_shipment_id ON shipments.shipment_items (shipment_id);

INSERT INTO shipments.schema_migrations (version)
VALUES ('20261202105313_InitialCreate')
ON CONFLICT DO NOTHING;
`

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	_, err := pool.Exec(ctx, shipmentsMigrationDDL)
	return err
}

type postgresStore struct {
	pool   *pgxpool.Pool
	signal *infrastructure.OutboxSignal
}

func (s *postgresStore) GetByID(ctx context.Context, id uuid.UUID) (*shpdomain.Shipment, error) {
	const sql = `
		SELECT id, shipment_number, order_id, order_number, recipient_name,
		       shipping_street, shipping_city, shipping_country, shipping_postal_code,
		       status, carrier, tracking_code, created_at_utc, updated_at_utc,
		       dispatched_at_utc, delivered_at_utc
		FROM shipments.shipments
		WHERE id = $1`
	return s.loadShipment(ctx, sql, id)
}

func (s *postgresStore) GetByOrderID(ctx context.Context, orderID uuid.UUID) (*shpdomain.Shipment, error) {
	const sql = `
		SELECT id, shipment_number, order_id, order_number, recipient_name,
		       shipping_street, shipping_city, shipping_country, shipping_postal_code,
		       status, carrier, tracking_code, created_at_utc, updated_at_utc,
		       dispatched_at_utc, delivered_at_utc
		FROM shipments.shipments
		WHERE order_id = $1`
	return s.loadShipment(ctx, sql, orderID)
}

func (s *postgresStore) loadShipment(ctx context.Context, query string, arg any) (*shpdomain.Shipment, error) {
	var sh shpdomain.Shipment
	var statusStr string
	var err error
	if tx, _, ok := infrastructure.AmbientTx(ctx); ok {
		err = tx.QueryRow(ctx, query + " FOR UPDATE", arg).Scan(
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

func (s *postgresStore) InsertShipment(ctx context.Context, sh *shpdomain.Shipment) error {
	return infrastructure.RunInTx(ctx, s.pool, func(ctx context.Context, tx pgx.Tx, afterCommit func(func())) error {
		const sql = `
			INSERT INTO shipments.shipments (
				id, shipment_number, order_id, order_number, recipient_name,
				shipping_street, shipping_city, shipping_country, shipping_postal_code,
				status, carrier, tracking_code, created_at_utc, updated_at_utc,
				dispatched_at_utc, delivered_at_utc
			) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16)
			ON CONFLICT (order_id) DO NOTHING`
		tag, err := tx.Exec(
			ctx,
			sql,
			sh.ID, sh.ShipmentNumber, sh.OrderID, sh.OrderNumber, sh.RecipientName,
			sh.ShippingStreet, sh.ShippingCity, sh.ShippingCountry, sh.ShippingPostalCode,
			string(sh.Status), sh.Carrier, sh.TrackingCode, sh.CreatedAtUTC, sh.UpdatedAtUTC,
			sh.DispatchedAtUTC, sh.DeliveredAtUTC,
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
		if err := infrastructure.InsertOutboxEvents(ctx, tx, shipmentsOutboxQueries.InsertMessageSQL, events); err != nil {
			return err
		}
		sh.ClearDomainEvents()
		if len(events) > 0 {
			afterCommit(func() { s.signal.Notify() })
		}
		return nil
	})
}

func (s *postgresStore) SaveShipment(ctx context.Context, sh *shpdomain.Shipment) error {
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
		if err := infrastructure.InsertOutboxEvents(ctx, tx, shipmentsOutboxQueries.InsertMessageSQL, events); err != nil {
			return err
		}
		sh.ClearDomainEvents()
		if len(events) > 0 {
			afterCommit(func() { s.signal.Notify() })
		}
		return nil
	})
}

func formatOptUTC(t *time.Time) *string {
	if t == nil {
		return nil
	}
	s := domain.FormatUTC(*t)
	return &s
}

func (s *postgresStore) QueryShipments(ctx context.Context, status string) ([]shpapp.ShipmentResponse, error) {
	var statusPtr *string
	if strings.TrimSpace(status) != "" {
		st := strings.TrimSpace(status)
		statusPtr = &st
	}

	const headsSQL = `
		SELECT s.id, s.shipment_number, s.order_id, s.order_number, s.recipient_name,
		       s.shipping_street, s.shipping_city, s.shipping_country, s.shipping_postal_code,
		       s.status, s.carrier, s.tracking_code, s.created_at_utc, s.dispatched_at_utc, s.delivered_at_utc
		FROM shipments.shipments s
		WHERE ($1::text IS NULL OR s.status = $1)
		ORDER BY s.created_at_utc DESC
		LIMIT 100`

	rows, err := s.pool.Query(ctx, headsSQL, statusPtr)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	heads := make([]shpapp.ShipmentResponse, 0)
	shipmentIDs := make([]uuid.UUID, 0)
	idxByID := make(map[uuid.UUID]int)

	for rows.Next() {
		var sid, oid uuid.UUID
		var r shpapp.ShipmentResponse
		var createdAt time.Time
		var dispatchedAt, deliveredAt *time.Time
		if err := rows.Scan(
			&sid, &r.ShipmentNumber, &oid, &r.OrderNumber, &r.RecipientName,
			&r.ShippingStreet, &r.ShippingCity, &r.ShippingCountry, &r.ShippingPostalCode,
			&r.Status, &r.Carrier, &r.TrackingCode, &createdAt, &dispatchedAt, &deliveredAt,
		); err != nil {
			return nil, err
		}
		r.ID = sid.String()
		r.OrderID = oid.String()
		r.CreatedAtUTC = domain.FormatUTC(createdAt)
		r.DispatchedAtUTC = formatOptUTC(dispatchedAt)
		r.DeliveredAtUTC = formatOptUTC(deliveredAt)
		r.Items = make([]shpapp.ShipmentItemResponse, 0)

		idxByID[sid] = len(heads)
		shipmentIDs = append(shipmentIDs, sid)
		heads = append(heads, r)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if len(heads) == 0 {
		return heads, nil
	}

	const itemsSQL = `
		SELECT si.shipment_id, si.id, si.product_id, si.sku, si.product_name, si.quantity
		FROM shipments.shipment_items si
		WHERE si.shipment_id = ANY($1)
		ORDER BY si.sku ASC`

	iRows, err := s.pool.Query(ctx, itemsSQL, shipmentIDs)
	if err != nil {
		return nil, err
	}
	defer iRows.Close()

	for iRows.Next() {
		var sid, iid, pid uuid.UUID
		var it shpapp.ShipmentItemResponse
		if err := iRows.Scan(&sid, &iid, &pid, &it.SKU, &it.ProductName, &it.Quantity); err != nil {
			return nil, err
		}
		it.ID = iid.String()
		it.ProductID = pid.String()
		if idx, ok := idxByID[sid]; ok {
			heads[idx].Items = append(heads[idx].Items, it)
		}
	}
	return heads, iRows.Err()
}

func (s *postgresStore) QueryShipmentByID(ctx context.Context, id uuid.UUID) (*shpapp.ShipmentResponse, error) {
	const headSQL = `
		SELECT s.id, s.shipment_number, s.order_id, s.order_number, s.recipient_name,
		       s.shipping_street, s.shipping_city, s.shipping_country, s.shipping_postal_code,
		       s.status, s.carrier, s.tracking_code, s.created_at_utc, s.dispatched_at_utc, s.delivered_at_utc
		FROM shipments.shipments s
		WHERE s.id = $1`

	var sid, oid uuid.UUID
	var r shpapp.ShipmentResponse
	var createdAt time.Time
	var dispatchedAt, deliveredAt *time.Time
	err := s.pool.QueryRow(ctx, headSQL, id).Scan(
		&sid, &r.ShipmentNumber, &oid, &r.OrderNumber, &r.RecipientName,
		&r.ShippingStreet, &r.ShippingCity, &r.ShippingCountry, &r.ShippingPostalCode,
		&r.Status, &r.Carrier, &r.TrackingCode, &createdAt, &dispatchedAt, &deliveredAt,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	r.ID = sid.String()
	r.OrderID = oid.String()
	r.CreatedAtUTC = domain.FormatUTC(createdAt)
	r.DispatchedAtUTC = formatOptUTC(dispatchedAt)
	r.DeliveredAtUTC = formatOptUTC(deliveredAt)

	const itemsSQL = `
		SELECT si.id, si.product_id, si.sku, si.product_name, si.quantity
		FROM shipments.shipment_items si
		WHERE si.shipment_id = $1
		ORDER BY si.sku ASC`

	rows, err := s.pool.Query(ctx, itemsSQL, id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	items := make([]shpapp.ShipmentItemResponse, 0)
	for rows.Next() {
		var iid, pid uuid.UUID
		var it shpapp.ShipmentItemResponse
		if err := rows.Scan(&iid, &pid, &it.SKU, &it.ProductName, &it.Quantity); err != nil {
			return nil, err
		}
		it.ID = iid.String()
		it.ProductID = pid.String()
		items = append(items, it)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	r.Items = items
	return &r, nil
}

type Module struct {
	Service   *shpapp.Service
	Endpoints *shppres.Endpoints
	Outbox    *infrastructure.OutboxProcessor
}

func NewModule(
	pool *pgxpool.Pool,
	clock application.Clock,
	eventBus application.EventBus,
	registry *eventbus.TopicSubscriptionRegistry,
	guard *presentation.Guard,
	tracer application.SpanRecorder,
) *Module {
	signal := infrastructure.NewOutboxSignal()
	store := &postgresStore{pool: pool, signal: signal}
	svc := shpapp.NewService(store, clock, eventBus)
	endpoints := shppres.NewEndpoints(svc, guard)

	dispatchers := map[string][]infrastructure.DomainEventDispatcher{
		shpdomain.EventTypeShipmentDispatched: {
			{
				HandlerName: "ShipmentDispatchedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt shpdomain.ShipmentDispatchedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleShipmentDispatchedDomainEvent(ctx, evt)
				},
			},
		},
		shpdomain.EventTypeShipmentDelivered: {
			{
				HandlerName: "ShipmentDeliveredDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt shpdomain.ShipmentDeliveredDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleShipmentDeliveredDomainEvent(ctx, evt)
				},
			},
		},
	}

	registry.Subscribe(
		invie.EventNameOrderStockReserved,
		"shipments.order-stock-reserved",
		"OrderStockReservedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(invie.OrderStockReservedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, shipmentsInboxQueries, "shipments.order-stock-reserved", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnOrderStockReserved(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		ordie.EventNameOrderCancelled,
		"shipments.order-cancelled",
		"OrderCancelledIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(ordie.OrderCancelledIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, shipmentsInboxQueries, "shipments.order-cancelled", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnOrderCancelled(txCtx, typed)
			})
		},
	)

	outbox := infrastructure.NewOutboxProcessor("Shipments", pool, shipmentsOutboxQueries, signal, dispatchers, tracer)
	return &Module{
		Service:   svc,
		Endpoints: endpoints,
		Outbox:    outbox,
	}
}
