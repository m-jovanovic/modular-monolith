use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_common_domain::{AppError, OrbitResult};
use orbit_common_infrastructure::ModuleOutboxDispatcher;
use orbit_inventory_application::InventoryModuleApi;
use orbit_inventory_domain::{
    LowStockDetectedDomainEvent, OrderStockRejectedDomainEvent, OrderStockReservedDomainEvent,
};
use uuid::Uuid;

pub(crate) struct InventoryOutboxDispatcher {
    pub(crate) api: Arc<InventoryModuleApi>,
}

#[async_trait]
impl ModuleOutboxDispatcher for InventoryOutboxDispatcher {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str> {
        match event_type {
            OrderStockReservedDomainEvent::EVENT_TYPE => {
                vec!["OrderStockReservedDomainEventHandler"]
            }
            OrderStockRejectedDomainEvent::EVENT_TYPE => {
                vec!["OrderStockRejectedDomainEventHandler"]
            }
            LowStockDetectedDomainEvent::EVENT_TYPE => {
                vec!["LowStockDetectedDomainEventHandler"]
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
            "OrderStockReservedDomainEventHandler" => {
                let ev: OrderStockReservedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_order_stock_reserved_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            "OrderStockRejectedDomainEventHandler" => {
                let ev: OrderStockRejectedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_order_stock_rejected_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            "LowStockDetectedDomainEventHandler" => {
                let ev: LowStockDetectedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_low_stock_detected_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            _ => Ok(()),
        }
    }
}
