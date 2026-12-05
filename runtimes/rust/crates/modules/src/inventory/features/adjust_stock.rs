use crate::inventory::contracts::LowStockDetectedIntegrationEvent;
use crate::inventory::database::InventoryDb;
use crate::inventory::domain::InventoryErrors;
use crate::inventory::domain::LowStockDetectedDomainEvent;
use crate::inventory::features::permissions::PERM_MODIFY_INVENTORY;
use crate::inventory::InventoryModule;
use axum::extract::Extension;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use chrono::DateTime;
use chrono::Utc;
use orbit_common_application::publish_integration_event;
use orbit_common_application::DateTimeProvider;
use orbit_common_application::EventBus;
use orbit_common_application::Validator;
use orbit_common_domain::OrbitResult;
use orbit_common_presentation::api_problem;
use orbit_common_presentation::parse_uuid_param;
use orbit_common_presentation::require_permission;
use orbit_common_presentation::ApiJson;
use orbit_common_presentation::AuthOutcome;
use orbit_common_presentation::RawIdPath;
use serde::Deserialize;
use std::sync::Arc;
use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct AdjustStockCommand {
    pub product_id: Uuid,
    pub quantity_delta: i32,
    pub reorder_threshold: Option<i32>,
    pub reason: String,
}

pub struct AdjustStockHandler;

impl AdjustStockHandler {
    pub async fn handle(
        db: &InventoryDb,
        clock: &dyn DateTimeProvider,
        cmd: AdjustStockCommand,
    ) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.product_id, "ProductId");
        v.not_empty(&cmd.reason, "Reason");
        v.max_len(&cmd.reason, 250, "Reason");
        v.finish()?;

        let Some(mut item) = db.get_by_product_id(cmd.product_id).await? else {
            return Err(InventoryErrors::stock_item_not_found(cmd.product_id));
        };
        let movement = item.adjust(
            cmd.quantity_delta,
            cmd.reorder_threshold,
            &cmd.reason,
            clock.utc_now(),
        )?;
        let events = item.take_domain_events();
        db.update_stock_with_movement(&item, Some(&movement), &events)
            .await
    }
}

pub struct LowStockDetectedDomainEventHandler;

impl LowStockDetectedDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: LowStockDetectedDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            event_bus,
            &LowStockDetectedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                product_id: ev.product_id,
                sku: ev.sku,
                product_name: ev.product_name,
                available_quantity: ev.available_quantity,
                reorder_threshold: ev.reorder_threshold,
            },
        )
        .await
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct AdjustStockRequest {
    quantity_delta: i32,
    reorder_threshold: Option<i32>,
    #[serde(default)]
    reason: String,
}

pub(crate) async fn adjust_stock(
    State(module): State<Arc<InventoryModule>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_product_id): RawIdPath,
    ApiJson(req): ApiJson<AdjustStockRequest>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_MODIFY_INVENTORY) {
        return resp;
    }
    let product_id = match parse_uuid_param(&raw_product_id, "productId") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match AdjustStockHandler::handle(
        &module.db,
        module.clock.as_ref(),
        AdjustStockCommand {
            product_id,
            quantity_delta: req.quantity_delta,
            reorder_threshold: req.reorder_threshold,
            reason: req.reason,
        },
    )
    .await
    {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
