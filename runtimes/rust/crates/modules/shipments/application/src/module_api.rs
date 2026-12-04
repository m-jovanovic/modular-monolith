use std::sync::Arc;

use chrono::{DateTime, Utc};
use orbit_common_application::{DateTimeProvider, EventBus};
use orbit_common_domain::OrbitResult;
use orbit_inventory_integration_events::OrderStockReservedIntegrationEvent;
use orbit_orders_integration_events::OrderCancelledIntegrationEvent;
use orbit_shipments_domain::{ShipmentDeliveredDomainEvent, ShipmentDispatchedDomainEvent};
use uuid::Uuid;

use crate::abstractions::{ShipmentsReadRepository, ShipmentsRepository};
use crate::shipments::cancel_shipment_by_order::{
    CancelShipmentByOrderHandler, OrderCancelledIntegrationEventHandler,
};
use crate::shipments::confirm_shipment_delivery::{
    ConfirmShipmentDeliveryHandler, ShipmentDeliveredDomainEventHandler,
};
use crate::shipments::create_shipment_for_order::{
    CreateShipmentForOrderCommand, CreateShipmentForOrderHandler,
    OrderStockReservedIntegrationEventHandler,
};
use crate::shipments::dispatch_shipment::{
    DispatchShipmentCommand, DispatchShipmentHandler, ShipmentDispatchedDomainEventHandler,
};
use crate::shipments::get_shipment_by_id::GetShipmentByIdHandler;
use crate::shipments::get_shipments::{GetShipmentsHandler, ShipmentResponse};
use crate::shipments::mark_shipment_packed::MarkShipmentPackedHandler;
use crate::shipments::start_shipment_picking::StartShipmentPickingHandler;

pub struct ShipmentsModuleApi {
    repo: Arc<dyn ShipmentsRepository>,
    read_repo: Arc<dyn ShipmentsReadRepository>,
    clock: Arc<dyn DateTimeProvider>,
    event_bus: Arc<dyn EventBus>,
}

impl ShipmentsModuleApi {
    pub fn new(
        repo: Arc<dyn ShipmentsRepository>,
        read_repo: Arc<dyn ShipmentsReadRepository>,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
    ) -> Self {
        Self {
            repo,
            read_repo,
            clock,
            event_bus,
        }
    }

    pub async fn create_shipment_for_order(
        &self,
        cmd: CreateShipmentForOrderCommand,
    ) -> OrbitResult<Uuid> {
        CreateShipmentForOrderHandler::handle(self.repo.as_ref(), self.clock.as_ref(), cmd).await
    }

    pub async fn start_picking(&self, shipment_id: Uuid) -> OrbitResult<()> {
        StartShipmentPickingHandler::handle(self.repo.as_ref(), self.clock.as_ref(), shipment_id)
            .await
    }

    pub async fn mark_packed(&self, shipment_id: Uuid) -> OrbitResult<()> {
        MarkShipmentPackedHandler::handle(self.repo.as_ref(), self.clock.as_ref(), shipment_id)
            .await
    }

    pub async fn dispatch_shipment(&self, cmd: DispatchShipmentCommand) -> OrbitResult<()> {
        DispatchShipmentHandler::handle(self.repo.as_ref(), self.clock.as_ref(), cmd).await
    }

    pub async fn confirm_delivery(&self, shipment_id: Uuid) -> OrbitResult<()> {
        ConfirmShipmentDeliveryHandler::handle(self.repo.as_ref(), self.clock.as_ref(), shipment_id)
            .await
    }

    pub async fn cancel_shipment_by_order(&self, order_id: Uuid) -> OrbitResult<()> {
        CancelShipmentByOrderHandler::handle(self.repo.as_ref(), self.clock.as_ref(), order_id).await
    }

    pub async fn get_shipments(&self, status: Option<&str>, owner: Option<Uuid>) -> OrbitResult<Vec<ShipmentResponse>> {
        GetShipmentsHandler::handle(self.read_repo.as_ref(), status, owner).await
    }

    pub async fn get_shipment_by_id(&self, shipment_id: Uuid, owner: Option<Uuid>) -> OrbitResult<ShipmentResponse> {
        GetShipmentByIdHandler::handle(self.read_repo.as_ref(), shipment_id, owner).await
    }

    // Domain Event Handlers (Outbox -> EventBus)
    pub async fn on_shipment_dispatched_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ShipmentDispatchedDomainEvent,
    ) -> OrbitResult<()> {
        ShipmentDispatchedDomainEventHandler::handle(
            self.event_bus.as_ref(),
            event_id,
            occurred_on_utc,
            ev,
        )
        .await
    }

    pub async fn on_shipment_delivered_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ShipmentDeliveredDomainEvent,
    ) -> OrbitResult<()> {
        ShipmentDeliveredDomainEventHandler::handle(
            self.event_bus.as_ref(),
            event_id,
            occurred_on_utc,
            ev,
        )
        .await
    }

    // Inbound Integration Event Handlers
    pub async fn handle_order_stock_reserved(
        &self,
        ev: OrderStockReservedIntegrationEvent,
    ) -> OrbitResult<()> {
        OrderStockReservedIntegrationEventHandler::handle(
            self.repo.as_ref(),
            self.clock.as_ref(),
            ev,
        )
        .await
    }

    pub async fn handle_order_cancelled(
        &self,
        ev: OrderCancelledIntegrationEvent,
    ) -> OrbitResult<()> {
        OrderCancelledIntegrationEventHandler::handle(self.repo.as_ref(), self.clock.as_ref(), ev)
            .await
    }
}
