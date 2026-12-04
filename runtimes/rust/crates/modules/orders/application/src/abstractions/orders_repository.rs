use async_trait::async_trait;
use orbit_common_domain::{DomainEventEnvelope, OrbitResult};
use orbit_orders_domain::{Customer, Order};
use uuid::Uuid;

#[async_trait]
pub trait OrdersRepository: Send + Sync {
    async fn get_customer_by_id(&self, id: Uuid) -> OrbitResult<Option<Customer>>;
    async fn insert_customer(&self, customer: &Customer) -> OrbitResult<()>;
    async fn update_customer(&self, customer: &Customer) -> OrbitResult<()>;

    async fn get_order_by_id(&self, id: Uuid) -> OrbitResult<Option<Order>>;
    async fn insert_order(
        &self,
        new_customer: Option<&Customer>,
        order: &Order,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()>;
    async fn update_order(
        &self,
        order: &Order,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()>;
}
