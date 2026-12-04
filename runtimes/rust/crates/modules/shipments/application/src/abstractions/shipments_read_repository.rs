use async_trait::async_trait;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

use crate::shipments::get_shipments::ShipmentResponse;

#[async_trait]
pub trait ShipmentsReadRepository: Send + Sync {
    async fn get_shipments(&self, status: Option<&str>, owner: Option<Uuid>) -> OrbitResult<Vec<ShipmentResponse>>;
    async fn get_shipment_by_id(&self, shipment_id: Uuid, owner: Option<Uuid>) -> OrbitResult<Option<ShipmentResponse>>;
}
