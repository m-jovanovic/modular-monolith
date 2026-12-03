package infrastructure

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	catie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/integrationevents"
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
	invpres "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/presentation"
	ordie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/integrationevents"
	shpie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/integrationevents"
)

const SchemaName = "inventory"

var inventoryOutboxQueries = infrastructure.OutboxSQL{
	InsertMessageSQL: `
		INSERT INTO inventory.outbox_messages (id, type, content, trace_parent, occurred_on_utc, processed_on_utc, error)
		VALUES ($1, $2, $3, $4, $5, NULL, NULL)`,
	FetchPendingSQL: `
		SELECT id, type, content, trace_parent
		FROM inventory.outbox_messages
		WHERE processed_on_utc IS NULL
		ORDER BY occurred_on_utc ASC
		LIMIT $1
		FOR UPDATE SKIP LOCKED`,
	FetchConsumersSQL: `
		SELECT name
		FROM inventory.outbox_message_consumers
		WHERE outbox_message_id = $1`,
	InsertConsumerSQL: `
		INSERT INTO inventory.outbox_message_consumers (outbox_message_id, name)
		VALUES ($1, $2)
		ON CONFLICT DO NOTHING`,
	MarkProcessedSQL: `
		UPDATE inventory.outbox_messages
		SET processed_on_utc = $1, error = $2
		WHERE id = $3`,
	CountUnprocessedSQL: `
		SELECT COUNT(*)
		FROM inventory.outbox_messages
		WHERE processed_on_utc IS NULL`,
}

var inventoryInboxQueries = infrastructure.InboxSQL{
	CheckConsumerExistsSQL: `
		SELECT EXISTS (
			SELECT 1
			FROM inventory.inbox_message_consumers
			WHERE inbox_message_id = $1 AND name = $2
		)`,
	InsertInboxMessageSQL: `
		INSERT INTO inventory.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc)
		VALUES ($1, $2, $3, $4, $5)
		ON CONFLICT (id) DO NOTHING`,
	InsertInboxConsumerSQL: `
		INSERT INTO inventory.inbox_message_consumers (inbox_message_id, name)
		VALUES ($1, $2)`,
}

const inventoryMigrationDDL = `
CREATE SCHEMA IF NOT EXISTS inventory;

CREATE TABLE IF NOT EXISTS inventory.schema_migrations (
    version varchar(150) PRIMARY KEY,
    applied_at_utc timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS inventory.outbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    trace_parent varchar(128) NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NULL,
    error varchar(2000) NULL
);
CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
    ON inventory.outbox_messages (processed_on_utc, occurred_on_utc);

CREATE TABLE IF NOT EXISTS inventory.outbox_message_consumers (
    outbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (outbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS inventory.inbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS inventory.inbox_message_consumers (
    inbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (inbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS inventory.stock_items (
    id uuid PRIMARY KEY,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    product_name varchar(200) NOT NULL,
    quantity_on_hand integer NOT NULL,
    quantity_reserved integer NOT NULL,
    reorder_threshold integer NOT NULL,
    is_discontinued boolean NOT NULL,
    updated_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_stock_items_product_id ON inventory.stock_items (product_id);
CREATE UNIQUE INDEX IF NOT EXISTS ix_stock_items_sku ON inventory.stock_items (sku);

CREATE TABLE IF NOT EXISTS inventory.stock_movements (
    id uuid PRIMARY KEY,
    stock_item_id uuid NOT NULL,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    movement_type varchar(30) NOT NULL,
    quantity_delta integer NOT NULL,
    reference varchar(250) NOT NULL,
    occurred_at_utc timestamptz NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_stock_movements_product_id_occurred_at_utc
    ON inventory.stock_movements (product_id, occurred_at_utc);

CREATE TABLE IF NOT EXISTS inventory.stock_reservations (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL,
    order_number varchar(40) NOT NULL,
    recipient_name varchar(200) NOT NULL,
    shipping_street varchar(250) NOT NULL,
    shipping_city varchar(100) NOT NULL,
    shipping_country varchar(100) NOT NULL,
    shipping_postal_code varchar(30) NOT NULL,
    status varchar(30) NOT NULL,
    rejection_reason varchar(1000) NULL,
    created_at_utc timestamptz NOT NULL,
    updated_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_stock_reservations_order_id ON inventory.stock_reservations (order_id);

CREATE TABLE IF NOT EXISTS inventory.stock_reservation_lines (
    id uuid PRIMARY KEY,
    stock_reservation_id uuid NOT NULL REFERENCES inventory.stock_reservations(id) ON DELETE CASCADE,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    product_name varchar(200) NOT NULL,
    quantity integer NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_stock_reservation_lines_stock_reservation_id
    ON inventory.stock_reservation_lines (stock_reservation_id);

INSERT INTO inventory.schema_migrations (version)
VALUES ('20261202105254_InitialCreate')
ON CONFLICT DO NOTHING;
`

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	_, err := pool.Exec(ctx, inventoryMigrationDDL)
	return err
}

type postgresStore struct {
	pool   *pgxpool.Pool
	signal *infrastructure.OutboxSignal
}

func (s *postgresStore) ExecuteInTx(ctx context.Context, fn func(txCtx context.Context) error) error {
	if _, _, ok := infrastructure.AmbientTx(ctx); ok {
		return fn(ctx)
	}
	return infrastructure.ExecuteWithNewTx(ctx, s.pool, fn)
}

func (s *postgresStore) GetByProductID(ctx context.Context, productID uuid.UUID) (*invdomain.StockItem, error) {
	const sql = `
		SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved, reorder_threshold, is_discontinued, updated_at_utc, xmin::text
		FROM inventory.stock_items
		WHERE product_id = $1`

	var item invdomain.StockItem
	var err error
	if tx, _, ok := infrastructure.AmbientTx(ctx); ok {
		err = tx.QueryRow(ctx, sql, productID).Scan(
			&item.ID, &item.ProductID, &item.SKU, &item.ProductName,
			&item.QuantityOnHand, &item.QuantityReserved, &item.ReorderThreshold,
			&item.IsDiscontinued, &item.UpdatedAtUTC, &item.Xmin,
		)
	} else {
		err = s.pool.QueryRow(ctx, sql, productID).Scan(
			&item.ID, &item.ProductID, &item.SKU, &item.ProductName,
			&item.QuantityOnHand, &item.QuantityReserved, &item.ReorderThreshold,
			&item.IsDiscontinued, &item.UpdatedAtUTC, &item.Xmin,
		)
	}
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return &item, nil
}

func (s *postgresStore) InsertProvisionedStock(ctx context.Context, item *invdomain.StockItem, mv *invdomain.StockMovement) error {
	return infrastructure.RunInTx(ctx, s.pool, func(ctx context.Context, tx pgx.Tx, afterCommit func(func())) error {
		const insertItemSQL = `
			INSERT INTO inventory.stock_items (
				id, product_id, sku, product_name, quantity_on_hand, quantity_reserved,
				reorder_threshold, is_discontinued, updated_at_utc
			) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9)
			ON CONFLICT (product_id) DO NOTHING`
		tag, err := tx.Exec(
			ctx,
			insertItemSQL,
			item.ID, item.ProductID, item.SKU, item.ProductName,
			item.QuantityOnHand, item.QuantityReserved, item.ReorderThreshold,
			item.IsDiscontinued, item.UpdatedAtUTC,
		)
		if err != nil {
			return err
		}
		if tag.RowsAffected() > 0 && mv != nil {
			if err := insertMovementTx(ctx, tx, *mv); err != nil {
				return err
			}
		}
		events := item.DomainEvents()
		if err := infrastructure.InsertOutboxEvents(ctx, tx, inventoryOutboxQueries.InsertMessageSQL, events); err != nil {
			return err
		}
		item.ClearDomainEvents()
		if len(events) > 0 {
			afterCommit(func() { s.signal.Notify() })
		}
		return nil
	})
}

func (s *postgresStore) SaveStockMutation(ctx context.Context, item *invdomain.StockItem, mv *invdomain.StockMovement) error {
	return infrastructure.RunInTx(ctx, s.pool, func(ctx context.Context, tx pgx.Tx, afterCommit func(func())) error {
		if err := updateStockItemTx(ctx, tx, item); err != nil {
			return err
		}
		if mv != nil {
			if err := insertMovementTx(ctx, tx, *mv); err != nil {
				return err
			}
		}
		events := item.DomainEvents()
		if err := infrastructure.InsertOutboxEvents(ctx, tx, inventoryOutboxQueries.InsertMessageSQL, events); err != nil {
			return err
		}
		item.ClearDomainEvents()
		if len(events) > 0 {
			afterCommit(func() { s.signal.Notify() })
		}
		return nil
	})
}

func (s *postgresStore) GetReservationByOrderID(ctx context.Context, orderID uuid.UUID) (*invdomain.StockReservation, error) {
	tx, _, ok := infrastructure.AmbientTx(ctx)
	if !ok {
		return nil, fmt.Errorf("GetReservationByOrderID requires active transaction")
	}

	const sql = `
		SELECT id, order_id, order_number, recipient_name, shipping_street, shipping_city,
		       shipping_country, shipping_postal_code, status, rejection_reason, created_at_utc, updated_at_utc
		FROM inventory.stock_reservations
		WHERE order_id = $1`
	var r invdomain.StockReservation
	var statusStr string
	err := tx.QueryRow(ctx, sql, orderID).Scan(
		&r.ID, &r.OrderID, &r.OrderNumber, &r.RecipientName,
		&r.ShippingStreet, &r.ShippingCity, &r.ShippingCountry, &r.ShippingPostalCode,
		&statusStr, &r.RejectionReason, &r.CreatedAtUTC, &r.UpdatedAtUTC,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	r.Status = invdomain.ReservationStatus(statusStr)

	const linesSQL = `
		SELECT id, stock_reservation_id, product_id, sku, product_name, quantity
		FROM inventory.stock_reservation_lines
		WHERE stock_reservation_id = $1`
	rows, err := tx.Query(ctx, linesSQL, r.ID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	for rows.Next() {
		var l invdomain.StockReservationLine
		if err := rows.Scan(&l.ID, &l.StockReservationID, &l.ProductID, &l.SKU, &l.ProductName, &l.Quantity); err != nil {
			return nil, err
		}
		r.Lines = append(r.Lines, l)
	}
	return &r, rows.Err()
}

func (s *postgresStore) GetByProductIDsForUpdate(ctx context.Context, productIDs []uuid.UUID) (map[uuid.UUID]*invdomain.StockItem, error) {
	result := make(map[uuid.UUID]*invdomain.StockItem, len(productIDs))
	if len(productIDs) == 0 {
		return result, nil
	}
	tx, _, ok := infrastructure.AmbientTx(ctx)
	if !ok {
		return nil, fmt.Errorf("GetByProductIDsForUpdate requires active transaction")
	}

	const sql = `
		SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved, reorder_threshold, is_discontinued, updated_at_utc, xmin::text
		FROM inventory.stock_items
		WHERE product_id = ANY($1)
		ORDER BY product_id
		FOR UPDATE`

	rows, err := tx.Query(ctx, sql, productIDs)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	for rows.Next() {
		item := &invdomain.StockItem{}
		if err := rows.Scan(
			&item.ID, &item.ProductID, &item.SKU, &item.ProductName,
			&item.QuantityOnHand, &item.QuantityReserved, &item.ReorderThreshold,
			&item.IsDiscontinued, &item.UpdatedAtUTC, &item.Xmin,
		); err != nil {
			return nil, err
		}
		result[item.ProductID] = item
	}
	return result, rows.Err()
}

func (s *postgresStore) SaveReservationBatch(
	ctx context.Context,
	mutatedItems []*invdomain.StockItem,
	movements []invdomain.StockMovement,
	reservation *invdomain.StockReservation,
	isNewReservation bool,
) error {
	return infrastructure.RunInTx(ctx, s.pool, func(ctx context.Context, tx pgx.Tx, afterCommit func(func())) error {
		var allEvents []domain.DomainEvent

		for _, item := range mutatedItems {
			if err := updateStockItemTx(ctx, tx, item); err != nil {
				return err
			}
			allEvents = append(allEvents, item.DomainEvents()...)
			item.ClearDomainEvents()
		}

		for _, mv := range movements {
			if err := insertMovementTx(ctx, tx, mv); err != nil {
				return err
			}
		}

		if isNewReservation {
			const insertResSQL = `
				INSERT INTO inventory.stock_reservations (
					id, order_id, order_number, recipient_name, shipping_street, shipping_city,
					shipping_country, shipping_postal_code, status, rejection_reason, created_at_utc, updated_at_utc
				) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12)`
			if _, err := tx.Exec(
				ctx,
				insertResSQL,
				reservation.ID, reservation.OrderID, reservation.OrderNumber, reservation.RecipientName,
				reservation.ShippingStreet, reservation.ShippingCity, reservation.ShippingCountry, reservation.ShippingPostalCode,
				string(reservation.Status), reservation.RejectionReason, reservation.CreatedAtUTC, reservation.UpdatedAtUTC,
			); err != nil {
				return err
			}

			const insertLineSQL = `
				INSERT INTO inventory.stock_reservation_lines (
					id, stock_reservation_id, product_id, sku, product_name, quantity
				) VALUES ($1, $2, $3, $4, $5, $6)`
			for _, line := range reservation.Lines {
				if _, err := tx.Exec(
					ctx,
					insertLineSQL,
					line.ID, line.StockReservationID, line.ProductID, line.SKU, line.ProductName, line.Quantity,
				); err != nil {
					return err
				}
			}
		} else {
			const updateResSQL = `
				UPDATE inventory.stock_reservations
				SET status = $2, updated_at_utc = $3
				WHERE id = $1`
			if _, err := tx.Exec(ctx, updateResSQL, reservation.ID, string(reservation.Status), reservation.UpdatedAtUTC); err != nil {
				return err
			}
		}

		allEvents = append(allEvents, reservation.DomainEvents()...)
		reservation.ClearDomainEvents()

		if err := infrastructure.InsertOutboxEvents(ctx, tx, inventoryOutboxQueries.InsertMessageSQL, allEvents); err != nil {
			return err
		}
		if len(allEvents) > 0 {
			afterCommit(func() { s.signal.Notify() })
		}
		return nil
	})
}

func updateStockItemTx(ctx context.Context, tx pgx.Tx, item *invdomain.StockItem) error {
	const sql = `
		UPDATE inventory.stock_items
		SET quantity_on_hand = $2,
		    quantity_reserved = $3,
		    reorder_threshold = $4,
		    is_discontinued = $5,
		    updated_at_utc = $6
		WHERE id = $1 AND xmin::text = $7`
	tag, err := tx.Exec(
		ctx,
		sql,
		item.ID,
		item.QuantityOnHand,
		item.QuantityReserved,
		item.ReorderThreshold,
		item.IsDiscontinued,
		item.UpdatedAtUTC,
		item.Xmin,
	)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return fmt.Errorf("optimistic concurrency conflict updating inventory.stock_items id=%s", item.ID)
	}
	return nil
}

func insertMovementTx(ctx context.Context, tx pgx.Tx, mv invdomain.StockMovement) error {
	const sql = `
		INSERT INTO inventory.stock_movements (
			id, stock_item_id, product_id, sku, movement_type, quantity_delta, reference, occurred_at_utc
		) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)`
	_, err := tx.Exec(
		ctx,
		sql,
		mv.ID, mv.StockItemID, mv.ProductID, mv.SKU,
		string(mv.MovementType), mv.QuantityDelta, mv.Reference, mv.OccurredAtUTC,
	)
	return err
}

func (s *postgresStore) QueryStockItems(ctx context.Context, lowStockOnly bool) ([]invapp.StockItemResponse, error) {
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

func (s *postgresStore) QueryStockByProductID(ctx context.Context, productID uuid.UUID) (*invapp.StockItemResponse, error) {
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

func (s *postgresStore) QueryStockMovements(ctx context.Context, productID *uuid.UUID, limit int) ([]invapp.StockMovementResponse, error) {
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

type Module struct {
	Service   *invapp.Service
	Endpoints *invpres.Endpoints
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
	svc := invapp.NewService(store, clock, eventBus)
	endpoints := invpres.NewEndpoints(svc, guard)

	dispatchers := map[string][]infrastructure.DomainEventDispatcher{
		invdomain.EventTypeOrderStockReserved: {
			{
				HandlerName: "OrderStockReservedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt invdomain.OrderStockReservedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleOrderStockReservedDomainEvent(ctx, evt)
				},
			},
		},
		invdomain.EventTypeOrderStockRejected: {
			{
				HandlerName: "OrderStockRejectedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt invdomain.OrderStockRejectedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleOrderStockRejectedDomainEvent(ctx, evt)
				},
			},
		},
		invdomain.EventTypeLowStockDetected: {
			{
				HandlerName: "LowStockDetectedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt invdomain.LowStockDetectedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleLowStockDetectedDomainEvent(ctx, evt)
				},
			},
		},
	}

	registry.Subscribe(
		catie.EventNameProductPublished,
		"inventory.product-published",
		"ProductPublishedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(catie.ProductPublishedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, inventoryInboxQueries, "inventory.product-published", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnProductPublished(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		catie.EventNameProductDiscontinued,
		"inventory.product-discontinued",
		"ProductDiscontinuedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(catie.ProductDiscontinuedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, inventoryInboxQueries, "inventory.product-discontinued", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnProductDiscontinued(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		ordie.EventNameOrderPlaced,
		"inventory.order-placed",
		"OrderPlacedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(ordie.OrderPlacedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, inventoryInboxQueries, "inventory.order-placed", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnOrderPlaced(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		ordie.EventNameOrderCancelled,
		"inventory.order-cancelled",
		"OrderCancelledIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(ordie.OrderCancelledIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, inventoryInboxQueries, "inventory.order-cancelled", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnOrderCancelled(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		shpie.EventNameShipmentDispatched,
		"inventory.shipment-dispatched",
		"ShipmentDispatchedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(shpie.ShipmentDispatchedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, inventoryInboxQueries, "inventory.shipment-dispatched", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnShipmentDispatched(txCtx, typed)
			})
		},
	)

	outbox := infrastructure.NewOutboxProcessor("Inventory", pool, inventoryOutboxQueries, signal, dispatchers, tracer)
	return &Module{
		Service:   svc,
		Endpoints: endpoints,
		Outbox:    outbox,
	}
}
