//! Business modules. Each module is a folder with contracts, domain, features and database
//! parts; other modules may only use its contracts (checked by the architecture tests).

// Wire names are persisted in the outbox and must survive Rust type renames.
macro_rules! impl_integration_event {
    ($event:ident, $wire_name:literal) => {
        impl modular_monolith_common::event_bus::IntegrationEvent for $event {
            const EVENT_TYPE_NAME: &'static str = $wire_name;

            fn event_id(&self) -> uuid::Uuid {
                self.id
            }

            fn occurred_on_utc(&self) -> chrono::DateTime<chrono::Utc> {
                self.occurred_on_utc
            }
        }
    };
}

pub mod catalog;
pub mod inventory;
pub mod orders;
pub mod shipments;
pub mod users;
