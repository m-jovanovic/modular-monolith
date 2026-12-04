use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_common_domain::{AppError, OrbitResult};
use orbit_common_infrastructure::ModuleOutboxDispatcher;
use orbit_users_application::UsersModuleApi;
use orbit_users_domain::{UserProfileUpdatedDomainEvent, UserRegisteredDomainEvent};
use uuid::Uuid;

pub(crate) struct UsersOutboxDispatcher {
    pub(crate) api: Arc<UsersModuleApi>,
}

#[async_trait]
impl ModuleOutboxDispatcher for UsersOutboxDispatcher {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str> {
        match event_type {
            UserRegisteredDomainEvent::EVENT_TYPE => vec!["UserRegisteredDomainEventHandler"],
            UserProfileUpdatedDomainEvent::EVENT_TYPE => {
                vec!["UserProfileUpdatedDomainEventHandler"]
            }
            _ => Vec::new(),
        }
    }

    async fn dispatch(
        &self,
        handler_name: &str,
        event_id: Uuid,
        _event_type: &str,
        occurred_on_utc: DateTime<Utc>,
        content: &serde_json::Value,
    ) -> OrbitResult<()> {
        match handler_name {
            "UserRegisteredDomainEventHandler" => {
                let ev: UserRegisteredDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_user_registered_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            "UserProfileUpdatedDomainEventHandler" => {
                let ev: UserProfileUpdatedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_user_profile_updated_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            _ => Ok(()),
        }
    }
}
