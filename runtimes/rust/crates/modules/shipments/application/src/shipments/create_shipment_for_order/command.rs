use orbit_shipments_domain::ShipmentItemInput;
use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct CreateShipmentForOrderCommand {
    pub order_id: Uuid,
    pub customer_id: Option<Uuid>,
    pub order_number: String,
    pub recipient_name: String,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub items: Vec<ShipmentItemInput>,
}
