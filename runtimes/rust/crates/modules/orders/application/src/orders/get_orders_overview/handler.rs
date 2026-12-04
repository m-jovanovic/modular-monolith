use orbit_common_domain::OrbitResult;

use crate::abstractions::OrdersReadRepository;

use super::OrdersOverviewResponse;

pub struct GetOrdersOverviewHandler;

impl GetOrdersOverviewHandler {
    pub async fn handle(
        read_repo: &dyn OrdersReadRepository,
    ) -> OrbitResult<OrdersOverviewResponse> {
        read_repo.get_overview().await
    }
}
