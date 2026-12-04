use orbit_common_domain::OrbitResult;
use uuid::Uuid;

use crate::abstractions::OrdersReadRepository;

use super::OrdersOverviewResponse;

pub struct GetOrdersOverviewHandler;

impl GetOrdersOverviewHandler {
    pub async fn handle(
        read_repo: &dyn OrdersReadRepository,
        customer_id: Option<Uuid>,
    ) -> OrbitResult<OrdersOverviewResponse> {
        read_repo.get_overview(customer_id).await
    }
}
