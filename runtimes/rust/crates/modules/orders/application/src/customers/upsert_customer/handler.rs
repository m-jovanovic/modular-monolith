use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_orders_domain::Customer;
use uuid::Uuid;

use crate::abstractions::OrdersRepository;

pub struct UpsertCustomerHandler;

impl UpsertCustomerHandler {
    pub async fn handle(
        repo: &dyn OrdersRepository,
        clock: &dyn DateTimeProvider,
        customer_id: Uuid,
        email: &str,
        first_name: &str,
        last_name: &str,
    ) -> OrbitResult<()> {
        if let Some(mut existing) = repo.get_customer_by_id(customer_id).await? {
            existing.update_name(first_name, last_name);
            repo.update_customer(&existing).await
        } else {
            let created = Customer::create(
                customer_id,
                email,
                first_name,
                last_name,
                clock.utc_now(),
            );
            repo.insert_customer(&created).await
        }
    }
}
