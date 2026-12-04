use orbit_common_application::{DateTimeProvider, Validator};
use orbit_common_domain::OrbitResult;
use orbit_shipments_domain::ShipmentErrors;

use crate::abstractions::ShipmentsRepository;

use super::DispatchShipmentCommand;

pub struct DispatchShipmentHandler;

impl DispatchShipmentHandler {
    pub async fn handle(
        repo: &dyn ShipmentsRepository,
        clock: &dyn DateTimeProvider,
        cmd: DispatchShipmentCommand,
    ) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.shipment_id, "ShipmentId");
        v.not_empty(&cmd.carrier, "Carrier");
        v.max_len(&cmd.carrier, 80, "Carrier");
        if let Some(ref tc) = cmd.tracking_code {
            v.max_len(tc, 80, "TrackingCode");
        }
        v.finish()?;

        let Some(mut shipment) = repo.get_by_id(cmd.shipment_id).await? else {
            return Err(ShipmentErrors::not_found(cmd.shipment_id));
        };
        shipment.dispatch(&cmd.carrier, cmd.tracking_code.as_deref(), clock.utc_now())?;
        let events = shipment.take_domain_events();
        repo.update(&shipment, &events).await
    }
}
