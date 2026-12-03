use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_common_application::{publish_integration_event, DateTimeProvider, EventBus, Validator};
use orbit_common_domain::{iso_utc, iso_utc_opt, DomainEventEnvelope, OrbitResult};
use orbit_inventory_integration_events::OrderStockReservedIntegrationEvent;
use orbit_orders_integration_events::OrderCancelledIntegrationEvent;
use orbit_shipments_domain::{
    Shipment, ShipmentDeliveredDomainEvent, ShipmentDispatchedDomainEvent, ShipmentErrors,
    ShipmentItemInput,
};
use orbit_shipments_integration_events::{
    ShipmentDeliveredIntegrationEvent, ShipmentDispatchedIntegrationEvent,
};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ShipmentItemResponse {
    pub id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity: i32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ShipmentResponse {
    pub id: Uuid,
    pub shipment_number: String,
    pub order_id: Uuid,
    pub order_number: String,
    pub recipient_name: String,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub status: String,
    pub carrier: Option<String>,
    pub tracking_code: Option<String>,
    #[serde(with = "iso_utc")]
    pub created_at_utc: DateTime<Utc>,
    #[serde(with = "iso_utc_opt")]
    pub dispatched_at_utc: Option<DateTime<Utc>>,
    #[serde(with = "iso_utc_opt")]
    pub delivered_at_utc: Option<DateTime<Utc>>,
    pub items: Vec<ShipmentItemResponse>,
}

#[async_trait]
pub trait ShipmentsRepository: Send + Sync {
    async fn get_by_id(&self, id: Uuid) -> OrbitResult<Option<Shipment>>;
    async fn get_by_order_id(&self, order_id: Uuid) -> OrbitResult<Option<Shipment>>;
    async fn insert(&self, shipment: &Shipment) -> OrbitResult<()>;
    async fn update(
        &self,
        shipment: &Shipment,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()>;
}

#[async_trait]
pub trait ShipmentsReadRepository: Send + Sync {
    async fn get_shipments(&self, status: Option<&str>) -> OrbitResult<Vec<ShipmentResponse>>;
    async fn get_shipment_by_id(&self, shipment_id: Uuid) -> OrbitResult<Option<ShipmentResponse>>;
}

#[derive(Debug, Clone)]
pub struct CreateShipmentForOrderCommand {
    pub order_id: Uuid,
    pub order_number: String,
    pub recipient_name: String,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub items: Vec<ShipmentItemInput>,
}

#[derive(Debug, Clone)]
pub struct DispatchShipmentCommand {
    pub shipment_id: Uuid,
    pub carrier: String,
    pub tracking_code: Option<String>,
}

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
        if let Some(existing) = self.repo.get_by_order_id(cmd.order_id).await? {
            return Ok(existing.id);
        }
        let shipment = Shipment::create(
            cmd.order_id,
            cmd.order_number,
            cmd.recipient_name,
            cmd.shipping_street,
            cmd.shipping_city,
            cmd.shipping_country,
            cmd.shipping_postal_code,
            cmd.items,
            self.clock.utc_now(),
        );
        self.repo.insert(&shipment).await?;
        Ok(shipment.id)
    }

    pub async fn start_picking(&self, shipment_id: Uuid) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(shipment_id, "ShipmentId");
        v.finish()?;

        let Some(mut shipment) = self.repo.get_by_id(shipment_id).await? else {
            return Err(ShipmentErrors::not_found(shipment_id));
        };
        shipment.start_picking(self.clock.utc_now())?;
        let events = shipment.take_domain_events();
        self.repo.update(&shipment, &events).await
    }

    pub async fn mark_packed(&self, shipment_id: Uuid) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(shipment_id, "ShipmentId");
        v.finish()?;

        let Some(mut shipment) = self.repo.get_by_id(shipment_id).await? else {
            return Err(ShipmentErrors::not_found(shipment_id));
        };
        shipment.mark_packed(self.clock.utc_now())?;
        let events = shipment.take_domain_events();
        self.repo.update(&shipment, &events).await
    }

    pub async fn dispatch_shipment(&self, cmd: DispatchShipmentCommand) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.shipment_id, "ShipmentId");
        v.not_empty(&cmd.carrier, "Carrier");
        v.max_len(&cmd.carrier, 80, "Carrier");
        if let Some(ref tc) = cmd.tracking_code {
            v.max_len(tc, 80, "TrackingCode");
        }
        v.finish()?;

        let Some(mut shipment) = self.repo.get_by_id(cmd.shipment_id).await? else {
            return Err(ShipmentErrors::not_found(cmd.shipment_id));
        };
        shipment.dispatch(
            &cmd.carrier,
            cmd.tracking_code.as_deref(),
            self.clock.utc_now(),
        )?;
        let events = shipment.take_domain_events();
        self.repo.update(&shipment, &events).await
    }

    pub async fn confirm_delivery(&self, shipment_id: Uuid) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(shipment_id, "ShipmentId");
        v.finish()?;

        let Some(mut shipment) = self.repo.get_by_id(shipment_id).await? else {
            return Err(ShipmentErrors::not_found(shipment_id));
        };
        shipment.confirm_delivery(self.clock.utc_now())?;
        let events = shipment.take_domain_events();
        self.repo.update(&shipment, &events).await
    }

    pub async fn cancel_shipment_by_order(&self, order_id: Uuid) -> OrbitResult<()> {
        let Some(mut shipment) = self.repo.get_by_order_id(order_id).await? else {
            return Ok(());
        };
        if shipment.cancel_before_dispatch(self.clock.utc_now()).is_err() {
            // If already dispatched or delivered, keep shipment active and preserve warehouse integrity.
            return Ok(());
        }
        let events = shipment.take_domain_events();
        self.repo.update(&shipment, &events).await
    }

    pub async fn get_shipments(&self, status: Option<&str>) -> OrbitResult<Vec<ShipmentResponse>> {
        let clean_status = status.map(str::trim).filter(|s| !s.is_empty());
        self.read_repo.get_shipments(clean_status).await
    }

    pub async fn get_shipment_by_id(&self, shipment_id: Uuid) -> OrbitResult<ShipmentResponse> {
        self.read_repo
            .get_shipment_by_id(shipment_id)
            .await?
            .ok_or_else(|| ShipmentErrors::not_found(shipment_id))
    }

    // Domain Event Handlers (Outbox -> EventBus)
    pub async fn on_shipment_dispatched_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ShipmentDispatchedDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            self.event_bus.as_ref(),
            &ShipmentDispatchedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                shipment_id: ev.shipment_id,
                shipment_number: ev.shipment_number,
                order_id: ev.order_id,
                carrier: ev.carrier,
                tracking_code: ev.tracking_code,
            },
        )
        .await
    }

    pub async fn on_shipment_delivered_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ShipmentDeliveredDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            self.event_bus.as_ref(),
            &ShipmentDeliveredIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                shipment_id: ev.shipment_id,
                shipment_number: ev.shipment_number,
                order_id: ev.order_id,
                delivered_at_utc: ev.delivered_at_utc,
            },
        )
        .await
    }

    // Inbound Integration Event Handlers
    pub async fn handle_order_stock_reserved(
        &self,
        ev: OrderStockReservedIntegrationEvent,
    ) -> OrbitResult<()> {
        let items = ev
            .reserved_items
            .into_iter()
            .map(|i| ShipmentItemInput {
                product_id: i.product_id,
                sku: i.sku,
                product_name: i.product_name,
                quantity: i.quantity,
            })
            .collect();
        self.create_shipment_for_order(CreateShipmentForOrderCommand {
            order_id: ev.order_id,
            order_number: ev.order_number,
            recipient_name: ev.recipient_name,
            shipping_street: ev.shipping_street,
            shipping_city: ev.shipping_city,
            shipping_country: ev.shipping_country,
            shipping_postal_code: ev.shipping_postal_code,
            items,
        })
        .await
        .map(|_| ())
    }

    pub async fn handle_order_cancelled(
        &self,
        ev: OrderCancelledIntegrationEvent,
    ) -> OrbitResult<()> {
        self.cancel_shipment_by_order(ev.order_id).await
    }
}
