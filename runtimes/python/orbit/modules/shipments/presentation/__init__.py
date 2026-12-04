from __future__ import annotations

from fastapi import APIRouter

from orbit.modules.shipments.application import ShipmentsApplication
from orbit.modules.shipments.presentation.shipments import (
    DispatchShipmentRequest,
    register_confirm_shipment_delivery_endpoint,
    register_dispatch_shipment_endpoint,
    register_get_shipment_by_id_endpoint,
    register_get_shipments_endpoint,
    register_mark_shipment_packed_endpoint,
    register_start_shipment_picking_endpoint,
)


def create_shipments_router(app_service: ShipmentsApplication) -> APIRouter:
    router = APIRouter(tags=["Shipments"])
    register_get_shipments_endpoint(router, app_service)
    register_get_shipment_by_id_endpoint(router, app_service)
    register_start_shipment_picking_endpoint(router, app_service)
    register_mark_shipment_packed_endpoint(router, app_service)
    register_dispatch_shipment_endpoint(router, app_service)
    register_confirm_shipment_delivery_endpoint(router, app_service)
    return router


__all__ = [
    "DispatchShipmentRequest",
    "create_shipments_router",
]
