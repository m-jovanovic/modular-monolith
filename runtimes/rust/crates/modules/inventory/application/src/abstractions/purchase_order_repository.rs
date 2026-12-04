use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_common_domain::OrbitResult;
use orbit_inventory_domain::{PurchaseOrder, PurchaseReceipt};
use uuid::Uuid;

#[async_trait]
pub trait PurchaseOrderRepository: Send + Sync {
    async fn insert_order(&self, order: &PurchaseOrder) -> OrbitResult<()>;
    async fn receive_order(
        &self,
        id: Uuid,
        receipt: &PurchaseReceipt,
        now: DateTime<Utc>,
    ) -> OrbitResult<()>;
    async fn cancel_order(&self, id: Uuid, now: DateTime<Utc>) -> OrbitResult<()>;
}
