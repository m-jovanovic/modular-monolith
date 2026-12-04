use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct PlaceOrderLineRequest {
    pub product_id: Uuid,
    pub quantity: i32,
}

#[derive(Debug, Clone)]
pub struct PlaceOrderCommand {
    pub customer_id: Uuid,
    pub fallback_email: Option<String>,
    pub recipient_name: Option<String>,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub items: Vec<PlaceOrderLineRequest>,
}
