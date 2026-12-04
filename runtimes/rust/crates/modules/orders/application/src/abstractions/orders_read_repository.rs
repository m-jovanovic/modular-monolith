use async_trait::async_trait;
use orbit_common_application::PagedList;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

use crate::orders::get_order_by_id::OrderResponse;
use crate::orders::get_orders_overview::OrdersOverviewResponse;

#[async_trait]
pub trait OrdersReadRepository: Send + Sync {
    async fn get_order_by_id(&self, order_id: Uuid) -> OrbitResult<Option<OrderResponse>>;
    async fn get_orders(
        &self,
        customer_id: Option<Uuid>,
        status: Option<&str>,
        page: i32,
        page_size: i32,
    ) -> OrbitResult<PagedList<OrderResponse>>;
    async fn get_overview(&self, customer_id: Option<Uuid>) -> OrbitResult<OrdersOverviewResponse>;
}
