mod command;
mod event_handler;
mod handler;

pub use command::UpdateUserProfileCommand;
pub use event_handler::UserProfileUpdatedDomainEventHandler;
pub use handler::UpdateUserProfileHandler;
