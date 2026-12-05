use crate::catalog::contracts::ProductPublishedIntegrationEvent;
use crate::inventory::database::InventoryDb;
use crate::inventory::domain::StockItem;
use modular_monolith_common_application::DateTimeProvider;
use modular_monolith_common_domain::AppResult;
use uuid::Uuid;

pub struct ProvisionStockItemHandler;

impl ProvisionStockItemHandler {
    pub async fn handle(
        db: &InventoryDb,
        clock: &dyn DateTimeProvider,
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
        clock: &dyn DateTimeProvider,
        ev: ProductPublishedIntegrationEvent,
    ) -> AppResult<()> {
        ProvisionStockItemHandler::handle(
            db,
            clock,
            ev.product_id,
            &ev.sku,
            &ev.name,
            ev.initial_stock_quantity,
            ev.reorder_threshold,
        )
        .await
    }
}
