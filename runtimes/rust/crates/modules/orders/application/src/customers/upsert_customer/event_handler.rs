use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_users_integration_events::UserRegisteredIntegrationEvent;

use crate::abstractions::OrdersRepository;

use super::UpsertCustomerHandler;

pub struct UserRegisteredIntegrationEventHandler;

impl UserRegisteredIntegrationEventHandler {
    pub async fn handle(
        repo: &dyn OrdersRepository,
        clock: &dyn DateTimeProvider,
        ev: UserRegisteredIntegrationEvent,
    ) -> OrbitResult<()> {
        UpsertCustomerHandler::handle(repo, clock, ev.user_id, &ev.email, &ev.first_name, &ev.last_name)
            .await
    }
}
