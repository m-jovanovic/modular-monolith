use orbit_common_domain::OrbitResult;
use uuid::Uuid;

use crate::abstractions::OrdersRepository;

pub struct UpdateCustomerProfileHandler;

impl UpdateCustomerProfileHandler {
    pub async fn handle(
        repo: &dyn OrdersRepository,
        user_id: Uuid,
        first_name: &str,
        last_name: &str,
    ) -> OrbitResult<()> {
        if let Some(mut existing) = repo.get_customer_by_id(user_id).await? {
            existing.update_name(first_name, last_name);
            repo.update_customer(&existing).await?;
        }
        Ok(())
    }
}
