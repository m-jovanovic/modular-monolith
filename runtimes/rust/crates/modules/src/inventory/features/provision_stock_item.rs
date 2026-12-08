use crate::catalog::contracts::ProductPublishedIntegrationEvent;
use crate::inventory::database::InventoryDb;
use crate::inventory::domain::StockItem;
use crate::inventory::features::demo_opening_stock::DemoOpeningStock;
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::kernel::Clock;
use uuid::Uuid;

pub struct ProvisionStockItemHandler;

impl ProvisionStockItemHandler {
    pub async fn handle(
        db: &InventoryDb,
        clock: &Clock,
        product_id: Uuid,
        sku: &str,
        product_name: &str,
        initial_quantity: i32,
        reorder_threshold: i32,
    ) -> AppResult<()> {
        if db.get_by_product_id(product_id).await?.is_some() {
            return Ok(());
        }
        let (item, movement) = StockItem::provision(
            product_id,
            sku,
            product_name,
            initial_quantity,
            reorder_threshold,
            clock.utc_now(),
        );
        db.insert_provisioned_stock(&item, movement.as_ref()).await
    }
}

pub struct ProductPublishedIntegrationEventHandler;

impl ProductPublishedIntegrationEventHandler {
    pub async fn handle(
        db: &InventoryDb,
        clock: &Clock,
        opening_stock: &DemoOpeningStock,
        ev: ProductPublishedIntegrationEvent,
    ) -> AppResult<()> {
        let (quantity, reorder_threshold) = opening_stock.for_sku(&ev.sku);
        ProvisionStockItemHandler::handle(
            db,
            clock,
            ev.product_id,
            &ev.sku,
            &ev.name,
            quantity,
            reorder_threshold,
        )
        .await
    }
}
