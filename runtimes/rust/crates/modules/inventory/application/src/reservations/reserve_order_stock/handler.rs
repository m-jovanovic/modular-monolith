use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_inventory_domain::{
    InventoryErrors, ReservedLineSnapshot, StockItem, StockReservation,
};
use uuid::Uuid;

use crate::abstractions::InventoryRepository;

use super::ReserveOrderStockCommand;

pub struct ReserveOrderStockHandler;

impl ReserveOrderStockHandler {
    pub async fn handle(
        repo: &dyn InventoryRepository,
        clock: &dyn DateTimeProvider,
        cmd: ReserveOrderStockCommand,
    ) -> OrbitResult<()> {
        if repo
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

        let mut locked_items = repo.get_by_product_ids_for_update(&distinct_ids).await?;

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
            return repo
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

        repo.save_new_reservation_atomic(&updated_items, &movements, &reservation, &all_events)
            .await
    }
}
