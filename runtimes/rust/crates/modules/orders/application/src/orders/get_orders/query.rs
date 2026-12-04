use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct GetOrdersQuery {
    pub customer_id: Option<Uuid>,
    pub status: Option<String>,
    pub page: i32,
    pub page_size: i32,
}
