use crate::catalog::contracts::ProductPublishedIntegrationEvent;
use crate::catalog::database::CatalogDb;
use crate::catalog::domain::CatalogErrors;
use crate::catalog::domain::ProductPublishedDomainEvent;
use crate::catalog::features::permissions::PERM_MODIFY_CATALOG;
use crate::catalog::CatalogModule;
use axum::extract::Extension;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use chrono::DateTime;
use chrono::Utc;
use modular_monolith_common_application::publish_integration_event;
use modular_monolith_common_application::DateTimeProvider;
use modular_monolith_common_application::EventBus;
use modular_monolith_common_application::Validator;
use modular_monolith_common_domain::AppResult;
use modular_monolith_common_presentation::api_problem;
use modular_monolith_common_presentation::parse_uuid_param;
use modular_monolith_common_presentation::require_permission;
use modular_monolith_common_presentation::AuthOutcome;
use modular_monolith_common_presentation::RawIdPath;
use std::sync::Arc;
use uuid::Uuid;

pub struct PublishProductHandler;

impl PublishProductHandler {
    pub async fn handle(
        db: &CatalogDb,
        clock: &dyn DateTimeProvider,
        product_id: Uuid,
    ) -> AppResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(product_id, "ProductId");
        v.finish()?;

        let Some(mut product) = db.get_product_by_id(product_id).await? else {
            return Err(CatalogErrors::product_not_found(product_id));
        };
        product.publish(clock.utc_now())?;
        let events = product.take_domain_events();
        db.update_product(&product, &events).await
    }
}

pub struct ProductPublishedDomainEventHandler;

impl ProductPublishedDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ProductPublishedDomainEvent,
    ) -> AppResult<()> {
        publish_integration_event(
            event_bus,
            &ProductPublishedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                product_id: ev.product_id,
                sku: ev.sku,
                name: ev.name,
                unit_price: ev.unit_price,
                currency: ev.currency,
                initial_stock_quantity: ev.initial_stock_quantity,
                reorder_threshold: ev.reorder_threshold,
            },
        )
        .await
    }
}

pub(crate) async fn publish_product(
    State(module): State<Arc<CatalogModule>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_MODIFY_CATALOG) {
        return resp;
    }
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match PublishProductHandler::handle(&module.db, module.clock.as_ref(), id).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
