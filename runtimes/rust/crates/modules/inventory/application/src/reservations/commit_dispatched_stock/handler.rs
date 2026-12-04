use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_inventory_domain::{ReservationStatus, StockItem};
use uuid::Uuid;

use crate::abstractions::InventoryRepository;

pub struct CommitDispatchedStockHandler;

impl CommitDispatchedStockHandler {
    pub async fn handle(
        repo: &dyn InventoryRepository,
        clock: &dyn DateTimeProvider,
        order_id: Uuid,
        shipment_number: &str,
    ) -> OrbitResult<()> {
        let Some(mut reservation) = repo.get_reservation_by_order_id(order_id).await? else {
            return Ok(());
        };
        if reservation.status != ReservationStatus::Reserved {
            return Ok(());
        }

        let utc_now = clock.utc_now();
        let mut product_ids: Vec<Uuid> = reservation.lines.iter().map(|l| l.product_id).collect();
        product_ids.sort();
        product_ids.dedup();

        let mut locked_items = repo.get_by_product_ids_for_update(&product_ids).await?;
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

        repo.update_existing_reservation_atomic(&updated_items, &movements, &reservation, &events)
            .await
    }
}
