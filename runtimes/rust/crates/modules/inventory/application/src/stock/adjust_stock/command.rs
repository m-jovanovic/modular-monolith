use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct AdjustStockCommand {
    pub product_id: Uuid,
    pub quantity_delta: i32,
    pub reorder_threshold: Option<i32>,
    pub reason: String,
}
