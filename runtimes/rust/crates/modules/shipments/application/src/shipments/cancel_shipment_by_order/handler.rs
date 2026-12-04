use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

use crate::abstractions::ShipmentsRepository;

pub struct CancelShipmentByOrderHandler;

impl CancelShipmentByOrderHandler {
    pub async fn handle(
        repo: &dyn ShipmentsRepository,
        clock: &dyn DateTimeProvider,
        order_id: Uuid,
    ) -> OrbitResult<()> {
        let Some(mut shipment) = repo.get_by_order_id(order_id).await? else {
            return Ok(());
        };
        if shipment.cancel_before_dispatch(clock.utc_now()).is_err() {
            // If already dispatched or delivered, keep shipment active and preserve warehouse integrity.
            return Ok(());
        }
        let events = shipment.take_domain_events();
        repo.update(&shipment, &events).await
    }
}
