use chrono::{DateTime, Utc};
use orbit_common_application::{publish_integration_event, EventBus};
use orbit_common_domain::OrbitResult;
use orbit_users_domain::UserRegisteredDomainEvent;
use orbit_users_integration_events::UserRegisteredIntegrationEvent;
use uuid::Uuid;

use crate::abstractions::UsersReadRepository;
use crate::users::get_user::GetUserHandler;

pub struct UserRegisteredDomainEventHandler;

impl UserRegisteredDomainEventHandler {
    pub async fn handle(
        read_repo: &dyn UsersReadRepository,
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: UserRegisteredDomainEvent,
    ) -> OrbitResult<()> {
        let user = GetUserHandler::handle(read_repo, ev.user_id).await?;
        publish_integration_event(
            event_bus,
            &UserRegisteredIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                user_id: user.id,
                email: user.email,
                first_name: user.first_name,
                last_name: user.last_name,
            },
        )
        .await
    }
}
