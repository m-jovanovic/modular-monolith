use crate::inventory::database::InventoryDb;
use crate::inventory::domain::ReservationStatus;
use crate::inventory::features::release_order_stock::apply_to_reserved_lines;
use crate::shipments::contracts::ShipmentDispatchedIntegrationEvent;
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::kernel::Clock;
use uuid::Uuid;

pub struct CommitDispatchedStockHandler;

impl CommitDispatchedStockHandler {
    pub async fn handle(
        db: &InventoryDb,
        clock: &Clock,
        order_id: Uuid,
        shipment_number: &str,
    ) -> AppResult<()> {
        db.in_tx(Self::commit(db, clock, order_id, shipment_number))
            .await
    }

    async fn commit(
        db: &InventoryDb,
        clock: &Clock,
        order_id: Uuid,
        shipment_number: &str,
    ) -> AppResult<()> {
        let Some(mut reservation) = db.get_reservation_by_order_id(order_id).await? else {
            return Ok(());
        };
        let was_released = match reservation.status {
            ReservationStatus::Reserved => false,
            ReservationStatus::Released => true,
            _ => return Ok(()),
        };

        let utc_now = clock.utc_now();
        reservation.mark_committed(utc_now);
        apply_to_reserved_lines(db, reservation, |item, quantity| {
            if was_released {
                item.dispatch_released(quantity, shipment_number, utc_now)
            } else {
                item.commit_dispatch(quantity, shipment_number, utc_now)
            }
        })
        .await
    }
}

pub struct ShipmentDispatchedIntegrationEventHandler;

impl ShipmentDispatchedIntegrationEventHandler {
    pub async fn handle(
        db: &InventoryDb,
        clock: &Clock,
        ev: ShipmentDispatchedIntegrationEvent,
    ) -> AppResult<()> {
        CommitDispatchedStockHandler::handle(db, clock, ev.order_id, &ev.shipment_number).await
    }
}
