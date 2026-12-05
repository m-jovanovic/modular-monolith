use crate::shipments::database::ShipmentsDb;
use crate::shipments::domain::ShipmentErrors;
use crate::shipments::features::permissions::PERM_MANAGE_SHIPMENTS;
use crate::shipments::ShipmentsModule;
use axum::extract::Extension;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use orbit_common_application::DateTimeProvider;
use orbit_common_application::Validator;
use orbit_common_domain::OrbitResult;
use orbit_common_presentation::api_problem;
use orbit_common_presentation::parse_uuid_param;
use orbit_common_presentation::require_permission;
use orbit_common_presentation::AuthOutcome;
use orbit_common_presentation::RawIdPath;
use std::sync::Arc;
use uuid::Uuid;

pub struct StartShipmentPickingHandler;

impl StartShipmentPickingHandler {
    pub async fn handle(
        db: &ShipmentsDb,
        clock: &dyn DateTimeProvider,
        shipment_id: Uuid,
    ) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(shipment_id, "ShipmentId");
        v.finish()?;

        let Some(mut shipment) = db.get_shipment(shipment_id).await? else {
            return Err(ShipmentErrors::not_found(shipment_id));
        };
        shipment.start_picking(clock.utc_now())?;
        let events = shipment.take_domain_events();
        db.update(&shipment, &events).await
    }
}

pub(crate) async fn start_picking(
    State(module): State<Arc<ShipmentsModule>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_MANAGE_SHIPMENTS) {
        return resp;
    }
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match StartShipmentPickingHandler::handle(&module.db, module.clock.as_ref(), id).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
