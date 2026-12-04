mod command;
mod event_handler;
mod handler;

pub use command::DispatchShipmentCommand;
pub use event_handler::ShipmentDispatchedDomainEventHandler;
pub use handler::DispatchShipmentHandler;
