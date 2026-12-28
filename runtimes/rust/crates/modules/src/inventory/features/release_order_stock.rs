use crate::inventory::database::InventoryDb;
use crate::inventory::domain::{ReservationStatus, StockItem, StockMovement, StockReservation};
use crate::shipments::contracts::OrderCancellationAcceptedIntegrationEvent;
use modular_monolith_common::domain::{AppError, AppResult};
use modular_monolith_common::kernel::Clock;
use uuid::Uuid;

pub struct ReleaseOrderStockHandler;

impl ReleaseOrderStockHandler {
    pub async fn handle(
        db: &InventoryDb,
        clock: &Clock,
        order_id: Uuid,
        order_number: &str,
    ) -> AppResult<()> {
        db.in_tx(Self::release(db, clock, order_id, order_number))
            .await
    }

    async fn release(
        db: &InventoryDb,
        clock: &Clock,
        order_id: Uuid,
        order_number: &str,
    ) -> AppResult<()> {
        let Some(mut reservation) = db.get_reservation_by_order_id(order_id).await? else {
            return Ok(());
        };
        if reservation.status != ReservationStatus::Reserved {
            return Ok(());
        }

        let utc_now = clock.utc_now();
        reservation.mark_released(utc_now);
        apply_to_reserved_lines(db, reservation, |item, quantity| {
            item.release_reservation(quantity, order_number, utc_now)
        })
        .await
    }
}

pub(super) async fn apply_to_reserved_lines(
    db: &InventoryDb,
    mut reservation: StockReservation,
    change: impl Fn(&mut StockItem, i32) -> StockMovement,
) -> AppResult<()> {
    let product_ids: Vec<Uuid> = reservation.lines.iter().map(|l| l.product_id).collect();
    let mut locked_items = db.get_by_product_ids_for_update(&product_ids).await?;

    let mut movements = Vec::new();
    let mut events = Vec::new();
    for line in &reservation.lines {
        let stock_item = locked_items.get_mut(&line.product_id).ok_or_else(|| {
            AppError::failure(
                "Inventory.MissingReservedStock",
                format!(
                    "Reservation {} references missing stock for product {}",
                    reservation.id, line.product_id
                ),
            )
        })?;
        movements.push(change(stock_item, line.quantity));
        events.extend(stock_item.take_domain_events());
    }
    events.extend(reservation.take_domain_events());

    let updated_items: Vec<_> = locked_items.into_values().collect();

    db.update_existing_reservation_atomic(&updated_items, &movements, &reservation, &events)
        .await
}

/// Stock goes back on sale only once Shipments has accepted the cancellation, so goods the
/// warehouse is already picking are never released and sold a second time.
pub struct OrderCancellationAcceptedIntegrationEventHandler;

impl OrderCancellationAcceptedIntegrationEventHandler {
    pub async fn handle(
        db: &InventoryDb,
        clock: &Clock,
        ev: OrderCancellationAcceptedIntegrationEvent,
    ) -> AppResult<()> {
        ReleaseOrderStockHandler::handle(db, clock, ev.order_id, &ev.order_number).await
    }
}
