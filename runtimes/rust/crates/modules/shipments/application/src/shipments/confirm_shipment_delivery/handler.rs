use orbit_common_application::{DateTimeProvider, Validator};
use orbit_common_domain::OrbitResult;
use orbit_shipments_domain::ShipmentErrors;
use uuid::Uuid;

use crate::abstractions::ShipmentsRepository;

pub struct ConfirmShipmentDeliveryHandler;

impl ConfirmShipmentDeliveryHandler {
    pub async fn handle(
        repo: &dyn ShipmentsRepository,
        clock: &dyn DateTimeProvider,
        shipment_id: Uuid,
    ) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(shipment_id, "ShipmentId");
        v.finish()?;

        let Some(mut shipment) = repo.get_by_id(shipment_id).await? else {
            return Err(ShipmentErrors::not_found(shipment_id));
        };
        shipment.confirm_delivery(clock.utc_now())?;
        let events = shipment.take_domain_events();
        repo.update(&shipment, &events).await
    }
}
