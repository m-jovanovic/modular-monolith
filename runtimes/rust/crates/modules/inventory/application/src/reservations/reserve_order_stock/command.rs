use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct ReserveOrderStockLine {
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity: i32,
}

#[derive(Debug, Clone)]
pub struct ReserveOrderStockCommand {
    pub order_id: Uuid,
    pub customer_id: Option<Uuid>,
    pub order_number: String,
    pub recipient_name: String,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub lines: Vec<ReserveOrderStockLine>,
}
