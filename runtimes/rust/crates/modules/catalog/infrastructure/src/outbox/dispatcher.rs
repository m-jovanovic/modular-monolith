use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_catalog_application::CatalogModuleApi;
use orbit_catalog_domain::{
    ProductDiscontinuedDomainEvent, ProductPriceUpdatedDomainEvent, ProductPublishedDomainEvent,
};
use orbit_common_domain::{AppError, OrbitResult};
use orbit_common_infrastructure::ModuleOutboxDispatcher;
use uuid::Uuid;

pub(crate) struct CatalogOutboxDispatcher {
    pub(crate) api: Arc<CatalogModuleApi>,
}

#[async_trait]
impl ModuleOutboxDispatcher for CatalogOutboxDispatcher {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str> {
        match event_type {
            ProductPublishedDomainEvent::EVENT_TYPE => vec!["ProductPublishedDomainEventHandler"],
            ProductPriceUpdatedDomainEvent::EVENT_TYPE => {
                vec!["ProductPriceUpdatedDomainEventHandler"]
            }
            ProductDiscontinuedDomainEvent::EVENT_TYPE => {
                vec!["ProductDiscontinuedDomainEventHandler"]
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
            "ProductPublishedDomainEventHandler" => {
                let ev: ProductPublishedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_product_published_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            "ProductPriceUpdatedDomainEventHandler" => {
                let ev: ProductPriceUpdatedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_product_price_updated_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            "ProductDiscontinuedDomainEventHandler" => {
                let ev: ProductDiscontinuedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_product_discontinued_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            _ => Ok(()),
        }
    }
}
