use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_shipments_domain::Shipment;
use uuid::Uuid;

use crate::abstractions::ShipmentsRepository;

use super::CreateShipmentForOrderCommand;

pub struct CreateShipmentForOrderHandler;

impl CreateShipmentForOrderHandler {
    pub async fn handle(
        repo: &dyn ShipmentsRepository,
        clock: &dyn DateTimeProvider,
        cmd: CreateShipmentForOrderCommand,
    ) -> OrbitResult<Uuid> {
        if let Some(existing) = repo.get_by_order_id(cmd.order_id).await? {
            return Ok(existing.id);
        }
        let shipment = Shipment::create(
            cmd.order_id,
            cmd.order_number,
            cmd.recipient_name,
            cmd.shipping_street,
            cmd.shipping_city,
            cmd.shipping_country,
            cmd.shipping_postal_code,
            cmd.items,
            clock.utc_now(),
        );
        repo.insert(&shipment, cmd.customer_id).await?;
        Ok(shipment.id)
    }
}
