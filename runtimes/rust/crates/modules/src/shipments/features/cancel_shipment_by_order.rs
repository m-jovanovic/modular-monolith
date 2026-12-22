use crate::orders::contracts::OrderCancelledIntegrationEvent;
use crate::shipments::contracts::OrderCancellationAcceptedIntegrationEvent;
use crate::shipments::database::ShipmentsDb;
use crate::shipments::domain::{decide_order_cancellation, OrderCancellationAcceptedDomainEvent};
use chrono::{DateTime, Utc};
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::event_bus::publish_integration_event;
use modular_monolith_common::event_bus::EventBus;
use modular_monolith_common::kernel::Clock;
use uuid::Uuid;

pub struct CancelShipmentByOrderHandler;

impl CancelShipmentByOrderHandler {
    /// The single decision point between a cancellation and the start of fulfilment. The order's
    /// advisory lock is shared with shipment creation, and the shipment row is locked, so a concurrent
    /// start of picking either commits first and refuses the cancellation here, or waits and finds the
    /// shipment cancelled. A refusal raises nothing: Orders learns from shipment-fulfilment-started that
    /// the order goes ahead. A cancellation that was already accepted was recorded with its tombstone.
    pub async fn handle(
        db: &ShipmentsDb,
        clock: &Clock,
        order_id: Uuid,
        order_number: &str,
    ) -> AppResult<()> {
        db.in_tx(async {
            let (already_accepted, _) = db.lock_order_and_get_state(order_id).await?;
            if already_accepted {
                return Ok(());
            }
            let mut shipment = db.get_shipment_by_order_for_update(order_id).await?;
            let Some(accepted) = decide_order_cancellation(
                order_id,
                order_number,
                shipment.as_mut(),
                clock.utc_now(),
            ) else {
                return Ok(());
            };
            if let Some(shipment) = shipment.as_mut() {
                let events = shipment.take_domain_events();
                db.update(shipment, &events).await?;
            }
            db.record_accepted_cancellation(order_id, &[accepted]).await
        })
        .await
    }
}

pub struct OrderCancelledIntegrationEventHandler;

impl OrderCancelledIntegrationEventHandler {
    pub async fn handle(
        db: &ShipmentsDb,
        clock: &Clock,
        ev: OrderCancelledIntegrationEvent,
    ) -> AppResult<()> {
        CancelShipmentByOrderHandler::handle(db, clock, ev.order_id, &ev.order_number).await
    }
}

pub struct OrderCancellationAcceptedDomainEventHandler;

impl OrderCancellationAcceptedDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderCancellationAcceptedDomainEvent,
    ) -> AppResult<()> {
        publish_integration_event(
            event_bus,
            &OrderCancellationAcceptedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                order_id: ev.order_id,
                order_number: ev.order_number,
            },
        )
        .await
    }
}
