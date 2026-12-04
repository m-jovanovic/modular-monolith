use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct DispatchShipmentCommand {
    pub shipment_id: Uuid,
    pub carrier: String,
    pub tracking_code: Option<String>,
}
