use crate::inventory::database::InventoryDb;
use crate::inventory::domain::PurchaseReceipt;
use crate::inventory::features::permissions::PERM_MODIFY_INVENTORY;
use crate::inventory::InventoryModule;
use axum::extract::Extension;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use modular_monolith_common_application::DateTimeProvider;
use modular_monolith_common_domain::AppResult;
use modular_monolith_common_presentation::api_problem;
use modular_monolith_common_presentation::parse_uuid_param;
use modular_monolith_common_presentation::require_permission;
use modular_monolith_common_presentation::ApiJson;
use modular_monolith_common_presentation::AuthOutcome;
use modular_monolith_common_presentation::RawIdPath;
use serde::Deserialize;
use std::sync::Arc;
use uuid::Uuid;

pub struct ReceivePurchaseOrderHandler;

impl ReceivePurchaseOrderHandler {
    pub async fn handle(
        db: &InventoryDb,
        clock: &dyn DateTimeProvider,
        id: Uuid,
        quantity: i32,
        reference: &str,
    ) -> AppResult<()> {
        let receipt = PurchaseReceipt::new(reference, quantity)?;
        db.receive_order(id, &receipt, clock.utc_now()).await
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ReceiveRequest {
    quantity: i32,
    receipt_reference: String,
}

pub(crate) async fn receive_purchase_order(
    State(module): State<Arc<InventoryModule>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
    ApiJson(req): ApiJson<ReceiveRequest>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|ext| &ext.0), PERM_MODIFY_INVENTORY) {
        return resp;
    }
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match ReceivePurchaseOrderHandler::handle(
        &module.db,
        module.clock.as_ref(),
        id,
        req.quantity,
        &req.receipt_reference,
    )
    .await
    {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
