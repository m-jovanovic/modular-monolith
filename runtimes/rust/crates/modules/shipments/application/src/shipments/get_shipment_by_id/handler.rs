use orbit_common_domain::OrbitResult;
use orbit_shipments_domain::ShipmentErrors;
use uuid::Uuid;

use crate::abstractions::ShipmentsReadRepository;
use crate::shipments::get_shipments::ShipmentResponse;

pub struct GetShipmentByIdHandler;

impl GetShipmentByIdHandler {
    pub async fn handle(
        read_repo: &dyn ShipmentsReadRepository,
        shipment_id: Uuid,
        owner: Option<uuid::Uuid>,
    ) -> OrbitResult<ShipmentResponse> {
        read_repo
            .get_shipment_by_id(shipment_id, owner)
            .await?
            .ok_or_else(|| ShipmentErrors::not_found(shipment_id))
    }
}
