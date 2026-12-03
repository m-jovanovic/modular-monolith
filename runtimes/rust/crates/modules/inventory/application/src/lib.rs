use std::collections::HashMap;
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_catalog_integration_events::{
    ProductDiscontinuedIntegrationEvent, ProductPublishedIntegrationEvent,
};
use orbit_common_application::{publish_integration_event, DateTimeProvider, EventBus, Validator};
use orbit_common_domain::{iso_utc, DomainEventEnvelope, OrbitResult};
use orbit_inventory_domain::{
    InventoryErrors, LowStockDetectedDomainEvent, OrderStockRejectedDomainEvent,
    OrderStockReservedDomainEvent, ReservationStatus, ReservedLineSnapshot, StockItem,
    StockMovement, StockReservation,
};
use orbit_inventory_integration_events::{
    LowStockDetectedIntegrationEvent, OrderStockRejectedIntegrationEvent,
    OrderStockReservedIntegrationEvent, ReservedOrderLineContract,
};
use orbit_orders_integration_events::{OrderCancelledIntegrationEvent, OrderPlacedIntegrationEvent};
use orbit_shipments_integration_events::ShipmentDispatchedIntegrationEvent;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StockItemResponse {
    pub id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity_on_hand: i32,
    pub quantity_reserved: i32,
    pub available_quantity: i32,
    pub reorder_threshold: i32,
    pub is_low_stock: bool,
    pub is_discontinued: bool,
    #[serde(with = "iso_utc")]
    pub updated_at_utc: DateTime<Utc>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StockMovementResponse {
    pub id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub movement_type: String,
    pub quantity_delta: i32,
    pub reference: String,
    #[serde(with = "iso_utc")]
    pub occurred_at_utc: DateTime<Utc>,
}

#[async_trait]
pub trait InventoryRepository: Send + Sync {
    async fn get_by_product_id(&self, product_id: Uuid) -> OrbitResult<Option<StockItem>>;
    async fn get_by_product_ids_for_update(
        &self,
        ordered_product_ids: &[Uuid],
    ) -> OrbitResult<HashMap<Uuid, StockItem>>;
    async fn get_reservation_by_order_id(
        &self,
        order_id: Uuid,
    ) -> OrbitResult<Option<StockReservation>>;

    async fn insert_provisioned_stock(
        &self,
        item: &StockItem,
        initial_movement: Option<&StockMovement>,
    ) -> OrbitResult<()>;

    async fn update_stock_with_movement(
        &self,
        item: &StockItem,
        movement: Option<&StockMovement>,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()>;

    async fn save_new_reservation_atomic(
        &self,
        updated_items: &[StockItem],
        movements: &[StockMovement],
        reservation: &StockReservation,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()>;

    async fn update_existing_reservation_atomic(
        &self,
        updated_items: &[StockItem],
        movements: &[StockMovement],
        reservation: &StockReservation,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()>;
}

#[async_trait]
pub trait InventoryReadRepository: Send + Sync {
    async fn get_stock_items(&self, low_stock_only: bool) -> OrbitResult<Vec<StockItemResponse>>;
    async fn get_stock_by_product(
        &self,
        product_id: Uuid,
    ) -> OrbitResult<Option<StockItemResponse>>;
    async fn get_stock_movements(
        &self,
        product_id: Option<Uuid>,
        limit: i32,
    ) -> OrbitResult<Vec<StockMovementResponse>>;
}

#[derive(Debug, Clone)]
pub struct RestockItemCommand {
    pub product_id: Uuid,
    pub quantity: i32,
    pub reference: String,
}

#[derive(Debug, Clone)]
pub struct AdjustStockCommand {
    pub product_id: Uuid,
    pub quantity_delta: i32,
    pub reorder_threshold: Option<i32>,
    pub reason: String,
}

#[derive(Debug, Clone)]
pub struct ReserveOrderStockLine {
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity: i32,
}

#[derive(Debug, Clone)]
pub struct ReserveOrderStockCommand {
    pub order_id: Uuid,
    pub order_number: String,
    pub recipient_name: String,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub lines: Vec<ReserveOrderStockLine>,
}

pub struct InventoryModuleApi {
    repo: Arc<dyn InventoryRepository>,
    read_repo: Arc<dyn InventoryReadRepository>,
    clock: Arc<dyn DateTimeProvider>,
    event_bus: Arc<dyn EventBus>,
}

impl InventoryModuleApi {
    pub fn new(
        repo: Arc<dyn InventoryRepository>,
        read_repo: Arc<dyn InventoryReadRepository>,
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

    pub async fn provision_stock_item(
        &self,
        product_id: Uuid,
        sku: &str,
        product_name: &str,
        initial_quantity: i32,
        reorder_threshold: i32,
    ) -> OrbitResult<()> {
        if self.repo.get_by_product_id(product_id).await?.is_some() {
            return Ok(());
        }
        let (item, movement) = StockItem::provision(
            product_id,
            sku,
            product_name,
            initial_quantity,
            reorder_threshold,
            self.clock.utc_now(),
        );
        self.repo
            .insert_provisioned_stock(&item, movement.as_ref())
            .await
    }

    pub async fn restock_item(&self, cmd: RestockItemCommand) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.product_id, "ProductId");
        v.check(
            cmd.quantity > 0,
            "Quantity.GreaterThanZero",
            "'Quantity' must be greater than zero.",
        );
        v.max_len(&cmd.reference, 250, "Reference");
        v.finish()?;

        let Some(mut item) = self.repo.get_by_product_id(cmd.product_id).await? else {
            return Err(InventoryErrors::stock_item_not_found(cmd.product_id));
        };
        let movement = item.restock(cmd.quantity, &cmd.reference, self.clock.utc_now())?;
        let events = item.take_domain_events();
        self.repo
            .update_stock_with_movement(&item, Some(&movement), &events)
            .await
    }

    pub async fn adjust_stock(&self, cmd: AdjustStockCommand) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.product_id, "ProductId");
        v.not_empty(&cmd.reason, "Reason");
        v.max_len(&cmd.reason, 250, "Reason");
        v.finish()?;

        let Some(mut item) = self.repo.get_by_product_id(cmd.product_id).await? else {
            return Err(InventoryErrors::stock_item_not_found(cmd.product_id));
        };
        let movement = item.adjust(
            cmd.quantity_delta,
            cmd.reorder_threshold,
            &cmd.reason,
            self.clock.utc_now(),
        )?;
        let events = item.take_domain_events();
        self.repo
            .update_stock_with_movement(&item, Some(&movement), &events)
            .await
    }

    pub async fn mark_stock_discontinued(&self, product_id: Uuid) -> OrbitResult<()> {
        let Some(mut item) = self.repo.get_by_product_id(product_id).await? else {
            return Ok(());
        };
        item.mark_discontinued(self.clock.utc_now());
        let events = item.take_domain_events();
        self.repo
            .update_stock_with_movement(&item, None, &events)
            .await
    }

    pub async fn reserve_order_stock(&self, cmd: ReserveOrderStockCommand) -> OrbitResult<()> {
        if self
            .repo
            .get_reservation_by_order_id(cmd.order_id)
            .await?
            .is_some()
        {
            return Ok(());
        }

        let utc_now = self.clock.utc_now();
        let mut distinct_ids: Vec<Uuid> = cmd.lines.iter().map(|l| l.product_id).collect();
        distinct_ids.sort();
        distinct_ids.dedup();

        let mut locked_items = self.repo.get_by_product_ids_for_update(&distinct_ids).await?;

        let mut shortages = Vec::new();
        for line in &cmd.lines {
            match locked_items.get(&line.product_id) {
                None => {
                    shortages.push(format!(
                        "SKU '{}' has not been provisioned in warehouse inventory.",
                        line.sku
                    ));
                }
                Some(stock_item) => {
                    if stock_item.available_quantity() < line.quantity {
                        shortages.push(format!(
                            "SKU '{}' requested {} but only {} available.",
                            line.sku,
                            line.quantity,
                            stock_item.available_quantity()
                        ));
                    }
                }
            }
        }

        if !shortages.is_empty() {
            let mut rejected = StockReservation::create_rejected(
                cmd.order_id,
                cmd.order_number,
                cmd.recipient_name,
                shortages.join(" "),
                utc_now,
            );
            let events = rejected.take_domain_events();
            return self
                .repo
                .save_new_reservation_atomic(&[], &[], &rejected, &events)
                .await;
        }

        let mut movements = Vec::with_capacity(cmd.lines.len());
        let mut reserved_snapshots = Vec::with_capacity(cmd.lines.len());
        let mut all_events = Vec::new();

        for line in &cmd.lines {
            let stock_item = locked_items.get_mut(&line.product_id).ok_or_else(|| {
                InventoryErrors::stock_item_not_found(line.product_id)
            })?;
            let mov = stock_item.reserve(line.quantity, &cmd.order_number, utc_now)?;
            movements.push(mov);
            reserved_snapshots.push(ReservedLineSnapshot {
                product_id: line.product_id,
                sku: stock_item.sku.clone(),
                product_name: stock_item.product_name.clone(),
                quantity: line.quantity,
            });
            all_events.extend(stock_item.take_domain_events());
        }

        let mut reservation = StockReservation::create_reserved(
            cmd.order_id,
            cmd.order_number,
            cmd.recipient_name,
            cmd.shipping_street,
            cmd.shipping_city,
            cmd.shipping_country,
            cmd.shipping_postal_code,
            reserved_snapshots,
            utc_now,
        );
        all_events.extend(reservation.take_domain_events());

        let updated_items: Vec<StockItem> = distinct_ids
            .iter()
            .filter_map(|id| locked_items.remove(id))
            .collect();

        self.repo
            .save_new_reservation_atomic(&updated_items, &movements, &reservation, &all_events)
            .await
    }

    pub async fn release_order_stock(
        &self,
        order_id: Uuid,
        order_number: &str,
    ) -> OrbitResult<()> {
        let Some(mut reservation) = self.repo.get_reservation_by_order_id(order_id).await? else {
            return Ok(());
        };
        if reservation.status != ReservationStatus::Reserved {
            return Ok(());
        }

        let utc_now = self.clock.utc_now();
        let mut product_ids: Vec<Uuid> = reservation.lines.iter().map(|l| l.product_id).collect();
        product_ids.sort();
        product_ids.dedup();

        let mut locked_items = self.repo.get_by_product_ids_for_update(&product_ids).await?;
        if !reservation.mark_released(utc_now) {
            return Ok(());
        }

        let mut movements = Vec::new();
        let mut events = Vec::new();
        for line in &reservation.lines {
            if let Some(stock_item) = locked_items.get_mut(&line.product_id) {
                let mov = stock_item.release_reservation(line.quantity, order_number, utc_now);
                movements.push(mov);
                events.extend(stock_item.take_domain_events());
            }
        }
        events.extend(reservation.take_domain_events());

        let updated_items: Vec<StockItem> = product_ids
            .iter()
            .filter_map(|id| locked_items.remove(id))
            .collect();

        self.repo
            .update_existing_reservation_atomic(&updated_items, &movements, &reservation, &events)
            .await
    }

    pub async fn commit_dispatched_stock(
        &self,
        order_id: Uuid,
        shipment_number: &str,
    ) -> OrbitResult<()> {
        let Some(mut reservation) = self.repo.get_reservation_by_order_id(order_id).await? else {
            return Ok(());
        };
        if reservation.status != ReservationStatus::Reserved {
            return Ok(());
        }

        let utc_now = self.clock.utc_now();
        let mut product_ids: Vec<Uuid> = reservation.lines.iter().map(|l| l.product_id).collect();
        product_ids.sort();
        product_ids.dedup();

        let mut locked_items = self.repo.get_by_product_ids_for_update(&product_ids).await?;
        if !reservation.mark_committed(utc_now) {
            return Ok(());
        }

        let mut movements = Vec::new();
        let mut events = Vec::new();
        for line in &reservation.lines {
            if let Some(stock_item) = locked_items.get_mut(&line.product_id) {
                let mov = stock_item.commit_dispatch(line.quantity, shipment_number, utc_now);
                movements.push(mov);
                events.extend(stock_item.take_domain_events());
            }
        }
        events.extend(reservation.take_domain_events());

        let updated_items: Vec<StockItem> = product_ids
            .iter()
            .filter_map(|id| locked_items.remove(id))
            .collect();

        self.repo
            .update_existing_reservation_atomic(&updated_items, &movements, &reservation, &events)
            .await
    }

    pub async fn get_stock_items(&self, low_stock_only: bool) -> OrbitResult<Vec<StockItemResponse>> {
        self.read_repo.get_stock_items(low_stock_only).await
    }

    pub async fn get_stock_by_product(&self, product_id: Uuid) -> OrbitResult<StockItemResponse> {
        self.read_repo
            .get_stock_by_product(product_id)
            .await?
            .ok_or_else(|| InventoryErrors::stock_item_not_found(product_id))
    }

    pub async fn get_stock_movements(
        &self,
        product_id: Option<Uuid>,
        limit: i32,
    ) -> OrbitResult<Vec<StockMovementResponse>> {
        let clamped = limit.clamp(1, 200);
        self.read_repo.get_stock_movements(product_id, clamped).await
    }

    // Domain Event Handlers (Outbox -> EventBus)
    pub async fn on_order_stock_reserved_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderStockReservedDomainEvent,
    ) -> OrbitResult<()> {
        let lines = ev
            .reserved_items
            .into_iter()
            .map(|i| ReservedOrderLineContract {
                product_id: i.product_id,
                sku: i.sku,
                product_name: i.product_name,
                quantity: i.quantity,
            })
            .collect();
        publish_integration_event(
            self.event_bus.as_ref(),
            &OrderStockReservedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                order_id: ev.order_id,
                order_number: ev.order_number,
                recipient_name: ev.recipient_name,
                shipping_street: ev.shipping_street,
                shipping_city: ev.shipping_city,
                shipping_country: ev.shipping_country,
                shipping_postal_code: ev.shipping_postal_code,
                reserved_items: lines,
            },
        )
        .await
    }

    pub async fn on_order_stock_rejected_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderStockRejectedDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            self.event_bus.as_ref(),
            &OrderStockRejectedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                order_id: ev.order_id,
                order_number: ev.order_number,
                reason: ev.reason,
            },
        )
        .await
    }

    pub async fn on_low_stock_detected_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: LowStockDetectedDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            self.event_bus.as_ref(),
            &LowStockDetectedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                product_id: ev.product_id,
                sku: ev.sku,
                product_name: ev.product_name,
                available_quantity: ev.available_quantity,
                reorder_threshold: ev.reorder_threshold,
            },
        )
        .await
    }

    // Inbound Integration Event Handlers
    pub async fn handle_product_published(
        &self,
        ev: ProductPublishedIntegrationEvent,
    ) -> OrbitResult<()> {
        self.provision_stock_item(
            ev.product_id,
            &ev.sku,
            &ev.name,
            ev.initial_stock_quantity,
            ev.reorder_threshold,
        )
        .await
    }

    pub async fn handle_product_discontinued(
        &self,
        ev: ProductDiscontinuedIntegrationEvent,
    ) -> OrbitResult<()> {
        self.mark_stock_discontinued(ev.product_id).await
    }

    pub async fn handle_order_placed(&self, ev: OrderPlacedIntegrationEvent) -> OrbitResult<()> {
        let lines = ev
            .items
            .into_iter()
            .map(|i| ReserveOrderStockLine {
                product_id: i.product_id,
                sku: i.sku,
                product_name: i.product_name,
                quantity: i.quantity,
            })
            .collect();
        self.reserve_order_stock(ReserveOrderStockCommand {
            order_id: ev.order_id,
            order_number: ev.order_number,
            recipient_name: ev.customer_name,
            shipping_street: ev.shipping_street,
            shipping_city: ev.shipping_city,
            shipping_country: ev.shipping_country,
            shipping_postal_code: ev.shipping_postal_code,
            lines,
        })
        .await
    }

    pub async fn handle_order_cancelled(
        &self,
        ev: OrderCancelledIntegrationEvent,
    ) -> OrbitResult<()> {
        self.release_order_stock(ev.order_id, &ev.order_number)
            .await
    }

    pub async fn handle_shipment_dispatched(
        &self,
        ev: ShipmentDispatchedIntegrationEvent,
    ) -> OrbitResult<()> {
        self.commit_dispatched_stock(ev.order_id, &ev.shipment_number)
            .await
    }
}
