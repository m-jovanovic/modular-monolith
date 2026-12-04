use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct RestockItemCommand {
    pub product_id: Uuid,
    pub quantity: i32,
    pub reference: String,
}
