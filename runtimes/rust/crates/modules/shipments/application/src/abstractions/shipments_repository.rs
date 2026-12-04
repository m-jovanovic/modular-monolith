use async_trait::async_trait;
use orbit_common_domain::{DomainEventEnvelope, OrbitResult};
use orbit_shipments_domain::Shipment;
use uuid::Uuid;

#[async_trait]
pub trait ShipmentsRepository: Send + Sync {
    async fn get_by_id(&self, id: Uuid) -> OrbitResult<Option<Shipment>>;
    async fn get_by_order_id(&self, order_id: Uuid) -> OrbitResult<Option<Shipment>>;
    async fn insert(&self, shipment: &Shipment, customer_id: Option<Uuid>) -> OrbitResult<()>;
    async fn update(
        &self,
        shipment: &Shipment,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()>;
}
