use rust_decimal::Decimal;
use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct CreateProductCommand {
    pub category_id: Uuid,
    pub sku: String,
    pub name: String,
    pub description: String,
    pub unit_price: Decimal,
    pub currency: String,
    pub weight_grams: i32,
    pub initial_stock_quantity: i32,
    pub reorder_threshold: i32,
    pub publish_immediately: bool,
}
