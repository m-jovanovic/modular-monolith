use chrono::{DateTime, Utc};
use orbit_common_application::{publish_integration_event, EventBus};
use orbit_common_domain::OrbitResult;
use orbit_users_domain::UserProfileUpdatedDomainEvent;
use orbit_users_integration_events::UserProfileUpdatedIntegrationEvent;
use uuid::Uuid;

pub struct UserProfileUpdatedDomainEventHandler;

impl UserProfileUpdatedDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: UserProfileUpdatedDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            event_bus,
            &UserProfileUpdatedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                user_id: ev.user_id,
                first_name: ev.first_name,
                last_name: ev.last_name,
            },
        )
        .await
    }
}
