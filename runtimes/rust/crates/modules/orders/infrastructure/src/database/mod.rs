mod migrations;

pub(crate) use migrations::MESSAGING_SQL;
pub use migrations::migrate_orders_schema;
