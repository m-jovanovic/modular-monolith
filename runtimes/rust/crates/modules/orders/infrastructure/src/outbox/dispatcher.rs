use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_common_domain::{AppError, OrbitResult};
use orbit_common_infrastructure::ModuleOutboxDispatcher;
use orbit_orders_application::OrdersModuleApi;
use orbit_orders_domain::{OrderCancelledDomainEvent, OrderPlacedDomainEvent};
use uuid::Uuid;

pub(crate) struct OrdersOutboxDispatcher {
    pub(crate) api: Arc<OrdersModuleApi>,
}

#[async_trait]
impl ModuleOutboxDispatcher for OrdersOutboxDispatcher {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str> {
        match event_type {
            OrderPlacedDomainEvent::EVENT_TYPE => vec!["OrderPlacedDomainEventHandler"],
            OrderCancelledDomainEvent::EVENT_TYPE => vec!["OrderCancelledDomainEventHandler"],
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
            "OrderPlacedDomainEventHandler" => {
                let ev: OrderPlacedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_order_placed_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            "OrderCancelledDomainEventHandler" => {
                let ev: OrderCancelledDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_order_cancelled_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            _ => Ok(()),
        }
    }
}
