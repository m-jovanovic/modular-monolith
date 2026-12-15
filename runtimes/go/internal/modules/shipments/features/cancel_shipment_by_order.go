package features

import (
	"context"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	ordcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/database"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

type CancelShipmentByOrderCommand struct {
	OrderID     uuid.UUID
	OrderNumber string
}

type CancelShipmentByOrderHandler struct {
	db    *database.DB
	clock common.Clock
}

func NewCancelShipmentByOrderHandler(db *database.DB, clock common.Clock) *CancelShipmentByOrderHandler {
	return &CancelShipmentByOrderHandler{db: db, clock: clock}
}

// Handle is the single decision point between a cancellation and the start of fulfilment. The shipment row is locked
// (FOR UPDATE in the ambient transaction), so a concurrent start of picking either commits first and refuses the
// cancellation here, or waits and finds the shipment cancelled. A refusal raises nothing: Orders learns from
// shipment-fulfilment-started that the order goes ahead.
func (h *CancelShipmentByOrderHandler) Handle(ctx context.Context, cmd CancelShipmentByOrderCommand) error {
	sh, err := h.db.GetShipmentByOrder(ctx, cmd.OrderID)
	if err != nil {
		return err
	}
	accepted := shpdomain.DecideOrderCancellation(cmd.OrderID, cmd.OrderNumber, sh, h.clock.NowUTC())
	if accepted == nil {
		return nil
	}
	if sh != nil {
		if err := h.db.SaveShipment(ctx, sh); err != nil {
			return err
		}
	}
	return h.db.RecordAcceptedCancellation(ctx, accepted)
}

// OrderCancelledIntegrationEventHandler decides an order's cancellation under the order's lock.
type OrderCancelledIntegrationEventHandler struct {
	handler *CancelShipmentByOrderHandler
}

func NewOrderCancelledIntegrationEventHandler(handler *CancelShipmentByOrderHandler) *OrderCancelledIntegrationEventHandler {
	return &OrderCancelledIntegrationEventHandler{handler: handler}
}

func (h *OrderCancelledIntegrationEventHandler) Handle(ctx context.Context, tx pgx.Tx, evt ordcontracts.OrderCancelledIntegrationEvent) error {
	if err := database.LockOrder(ctx, tx, evt.OrderID); err != nil {
		return err
	}
	decided, err := database.WasOrderCancelled(ctx, tx, evt.OrderID)
	if err != nil || decided {
		return err
	}
	return h.handler.Handle(ctx, CancelShipmentByOrderCommand{OrderID: evt.OrderID, OrderNumber: evt.OrderNumber})
}

// OrderCancellationAcceptedDomainEventHandler publishes the acceptance to Orders and Inventory.
type OrderCancellationAcceptedDomainEventHandler struct {
	eventBus eventbus.Bus
}

func NewOrderCancellationAcceptedDomainEventHandler(eventBus eventbus.Bus) *OrderCancellationAcceptedDomainEventHandler {
	return &OrderCancellationAcceptedDomainEventHandler{eventBus: eventBus}
}

func (h *OrderCancellationAcceptedDomainEventHandler) Handle(ctx context.Context, evt shpdomain.OrderCancellationAcceptedDomainEvent) error {
	return h.eventBus.Publish(ctx, contracts.OrderCancellationAcceptedIntegrationEvent{
		ID:            evt.ID,
		OccurredAtUTC: evt.OccurredAtUTC,
		OrderID:       evt.OrderID,
		OrderNumber:   evt.OrderNumber,
	})
}
