use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct UpdateProductDetailsCommand {
    pub product_id: Uuid,
    pub name: String,
    pub description: String,
    pub weight_grams: i32,
}
