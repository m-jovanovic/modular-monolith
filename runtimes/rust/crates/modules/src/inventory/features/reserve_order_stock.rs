use crate::inventory::contracts::OrderStockRejectedIntegrationEvent;
use crate::inventory::contracts::OrderStockReservedIntegrationEvent;
use crate::inventory::contracts::ReservedOrderLineContract;
use crate::inventory::database::InventoryDb;
use crate::inventory::domain::InventoryErrors;
use crate::inventory::domain::OrderStockRejectedDomainEvent;
use crate::inventory::domain::OrderStockReservedDomainEvent;
use crate::inventory::domain::ReservedLineSnapshot;
use crate::inventory::domain::StockItem;
use crate::inventory::domain::StockReservation;
use crate::orders::contracts::OrderPlacedIntegrationEvent;
use chrono::DateTime;
use chrono::Utc;
use modular_monolith_common_application::publish_integration_event;
use modular_monolith_common_application::DateTimeProvider;
use modular_monolith_common_application::EventBus;
use modular_monolith_common_domain::AppResult;
use uuid::Uuid;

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
    pub customer_id: Option<Uuid>,
    pub order_number: String,
    pub recipient_name: String,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub lines: Vec<ReserveOrderStockLine>,
}

pub struct ReserveOrderStockHandler;

impl ReserveOrderStockHandler {
    pub async fn handle(
        db: &InventoryDb,
        clock: &dyn DateTimeProvider,
        cmd: ReserveOrderStockCommand,
    ) -> AppResult<()> {
        if db
            .get_reservation_by_order_id(cmd.order_id)
            .await?
            .is_some()
        {
            return Ok(());
        }

        let utc_now = clock.utc_now();
        let mut distinct_ids: Vec<Uuid> = cmd.lines.iter().map(|l| l.product_id).collect();
        distinct_ids.sort();
        distinct_ids.dedup();

        let mut locked_items = db.get_by_product_ids_for_update(&distinct_ids).await?;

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
            return db
                .save_new_reservation_atomic(&[], &[], &rejected, &events)
                .await;
        }

        let mut movements = Vec::with_capacity(cmd.lines.len());
        let mut reserved_snapshots = Vec::with_capacity(cmd.lines.len());
        let mut all_events = Vec::new();

        for line in &cmd.lines {
            let stock_item = locked_items
                .get_mut(&line.product_id)
                .ok_or_else(|| InventoryErrors::stock_item_not_found(line.product_id))?;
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
            cmd.customer_id,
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

        db.save_new_reservation_atomic(&updated_items, &movements, &reservation, &all_events)
            .await
    }
}

pub struct OrderPlacedIntegrationEventHandler;

impl OrderPlacedIntegrationEventHandler {
    pub async fn handle(
        db: &InventoryDb,
        clock: &dyn DateTimeProvider,
        ev: OrderPlacedIntegrationEvent,
    ) -> AppResult<()> {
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
        ReserveOrderStockHandler::handle(
            db,
            clock,
            ReserveOrderStockCommand {
                order_id: ev.order_id,
                customer_id: Some(ev.customer_id),
                order_number: ev.order_number,
                recipient_name: ev.recipient_name.unwrap_or(ev.customer_name),
                shipping_street: ev.shipping_street,
                shipping_city: ev.shipping_city,
                shipping_country: ev.shipping_country,
                shipping_postal_code: ev.shipping_postal_code,
                lines,
            },
        )
        .await
    }
}

pub struct OrderStockReservedDomainEventHandler;

impl OrderStockReservedDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderStockReservedDomainEvent,
    ) -> AppResult<()> {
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
            event_bus,
            &OrderStockReservedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                order_id: ev.order_id,
                customer_id: ev.customer_id,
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
}

pub struct OrderStockRejectedDomainEventHandler;

impl OrderStockRejectedDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderStockRejectedDomainEvent,
    ) -> AppResult<()> {
        publish_integration_event(
            event_bus,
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
}
