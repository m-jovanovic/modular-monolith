use std::collections::HashMap;

use async_trait::async_trait;
use orbit_common_domain::{DomainEventEnvelope, OrbitResult};
use orbit_inventory_domain::{StockItem, StockMovement, StockReservation};
use uuid::Uuid;

#[async_trait]
pub trait InventoryRepository: super::PurchaseOrderRepository + Send + Sync {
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
