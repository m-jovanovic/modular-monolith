use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct SearchProductsQuery {
    pub search_term: Option<String>,
    pub category_id: Option<Uuid>,
    pub status: Option<String>,
    pub page: i32,
    pub page_size: i32,
}
