use orbit_common_domain::OrbitResult;
use orbit_orders_domain::OrderErrors;
use uuid::Uuid;

use crate::abstractions::OrdersReadRepository;

use super::OrderResponse;

pub struct GetOrderByIdHandler;

impl GetOrderByIdHandler {
    pub async fn handle(
        read_repo: &dyn OrdersReadRepository,
        order_id: Uuid,
        owner: Option<Uuid>,
    ) -> OrbitResult<OrderResponse> {
        read_repo
            .get_order_by_id(order_id)
            .await?
            .filter(|order| owner.is_none_or(|id| id == order.customer_id))
            .ok_or_else(|| OrderErrors::not_found(order_id))
    }
}
