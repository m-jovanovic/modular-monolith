use orbit_common_domain::OrbitResult;

use crate::abstractions::ShipmentsReadRepository;

use super::ShipmentResponse;

pub struct GetShipmentsHandler;

impl GetShipmentsHandler {
    pub async fn handle(
        read_repo: &dyn ShipmentsReadRepository,
        status: Option<&str>,
        owner: Option<uuid::Uuid>,
    ) -> OrbitResult<Vec<ShipmentResponse>> {
        let clean_status = status.map(str::trim).filter(|s| !s.is_empty());
        read_repo.get_shipments(clean_status, owner).await
    }
}
