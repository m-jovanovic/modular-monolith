use orbit_common_domain::OrbitResult;
use orbit_users_integration_events::UserProfileUpdatedIntegrationEvent;

use crate::abstractions::OrdersRepository;

use super::UpdateCustomerProfileHandler;

pub struct UserProfileUpdatedIntegrationEventHandler;

impl UserProfileUpdatedIntegrationEventHandler {
    pub async fn handle(
        repo: &dyn OrdersRepository,
        ev: UserProfileUpdatedIntegrationEvent,
    ) -> OrbitResult<()> {
        UpdateCustomerProfileHandler::handle(repo, ev.user_id, &ev.first_name, &ev.last_name).await
    }
}
