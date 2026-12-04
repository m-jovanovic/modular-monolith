use orbit_common_application::PagedList;
use orbit_common_domain::OrbitResult;

use crate::abstractions::OrdersReadRepository;
use crate::orders::get_order_by_id::OrderResponse;

use super::GetOrdersQuery;

pub struct GetOrdersHandler;

impl GetOrdersHandler {
    pub async fn handle(
        read_repo: &dyn OrdersReadRepository,
        query: GetOrdersQuery,
    ) -> OrbitResult<PagedList<OrderResponse>> {
        let page = query.page.max(1);
        let page_size = query.page_size.clamp(1, 100);
        let status = query
            .status
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty());
        read_repo
            .get_orders(query.customer_id, status, page, page_size)
            .await
    }
}
