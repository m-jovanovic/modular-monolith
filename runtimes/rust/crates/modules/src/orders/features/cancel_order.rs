use crate::orders::contracts::OrderCancelledIntegrationEvent;
use crate::orders::database::OrdersDb;
use crate::orders::domain::OrderCancelledDomainEvent;
use crate::orders::domain::OrderErrors;
use crate::orders::features::permissions::PERM_CREATE_ORDERS;
use crate::orders::features::permissions::PERM_MANAGE_ORDERS;
use crate::orders::OrdersModule;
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
use modular_monolith_common_presentation::OptionalJson;
use modular_monolith_common_presentation::RawIdPath;
use serde::Deserialize;
use std::sync::Arc;
use uuid::Uuid;

pub struct CancelOrderHandler;

impl CancelOrderHandler {
    pub async fn handle(
        db: &OrdersDb,
        clock: &dyn DateTimeProvider,
        order_id: Uuid,
        reason: &str,
        owner: Option<Uuid>,
    ) -> AppResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(order_id, "OrderId");
        v.max_len(reason, 500, "Reason");
        v.finish()?;

        let Some(mut order) = db.get_order_by_id(order_id).await? else {
            return Err(OrderErrors::not_found(order_id));
        };
        if owner.is_some_and(|id| id != order.customer_id) {
            return Err(OrderErrors::not_found(order_id));
        }
        order.cancel(reason, clock.utc_now())?;
        let events = order.take_domain_events();
        db.update_order(&order, &events).await
    }
}

pub struct OrderCancelledDomainEventHandler;

impl OrderCancelledDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderCancelledDomainEvent,
    ) -> AppResult<()> {
        publish_integration_event(
            event_bus,
            &OrderCancelledIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                order_id: ev.order_id,
                order_number: ev.order_number,
                reason: ev.reason,
            },
        )
        .await
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct CancelOrderRequest {
    reason: Option<String>,
}

pub(crate) async fn cancel_order(
    State(module): State<Arc<OrdersModule>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
    OptionalJson(req_opt): OptionalJson<CancelOrderRequest>,
) -> Response {
    let principal = match require_permission(auth.as_ref().map(|e| &e.0), PERM_CREATE_ORDERS) {
        Ok(p) => p,
        Err(resp) => return resp,
    };
    let owner = (!principal.has_permission(PERM_MANAGE_ORDERS)).then_some(principal.user_id);
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    let reason = req_opt
        .and_then(|r| r.reason)
        .unwrap_or_else(|| "Cancelled via API".to_string());

    match CancelOrderHandler::handle(&module.db, module.clock.as_ref(), id, &reason, owner).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
