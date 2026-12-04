from __future__ import annotations

from orbit.modules.shipments.presentation.shipments.confirm_shipment_delivery import (
    register_confirm_shipment_delivery_endpoint,
)
from orbit.modules.shipments.presentation.shipments.dispatch_shipment import (
    DispatchShipmentRequest,
    register_dispatch_shipment_endpoint,
)
from orbit.modules.shipments.presentation.shipments.get_shipment_by_id import register_get_shipment_by_id_endpoint
from orbit.modules.shipments.presentation.shipments.get_shipments import register_get_shipments_endpoint
from orbit.modules.shipments.presentation.shipments.mark_shipment_packed import register_mark_shipment_packed_endpoint
from orbit.modules.shipments.presentation.shipments.serializer import serialize_shipment
from orbit.modules.shipments.presentation.shipments.start_shipment_picking import (
    register_start_shipment_picking_endpoint,
)

__all__ = [
    "DispatchShipmentRequest",
    "register_confirm_shipment_delivery_endpoint",
    "register_dispatch_shipment_endpoint",
    "register_get_shipment_by_id_endpoint",
    "register_get_shipments_endpoint",
    "register_mark_shipment_packed_endpoint",
    "register_start_shipment_picking_endpoint",
    "serialize_shipment",
]
