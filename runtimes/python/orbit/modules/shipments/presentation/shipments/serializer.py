from __future__ import annotations

from typing import Any

from orbit.common.presentation import format_utc
from orbit.modules.shipments.application import ShipmentResponse


def serialize_shipment(s: ShipmentResponse) -> dict[str, Any]:
    return {
        "id": str(s.id),
        "shipmentNumber": s.shipment_number,
        "orderId": str(s.order_id),
        "orderNumber": s.order_number,
        "recipientName": s.recipient_name,
        "shippingStreet": s.shipping_street,
        "shippingCity": s.shipping_city,
        "shippingCountry": s.shipping_country,
        "shippingPostalCode": s.shipping_postal_code,
        "status": s.status,
        "carrier": s.carrier,
        "trackingCode": s.tracking_code,
        "createdAtUtc": format_utc(s.created_at_utc),
        "dispatchedAtUtc": format_utc(s.dispatched_at_utc),
        "deliveredAtUtc": format_utc(s.delivered_at_utc),
        "items": [
            {
                "id": str(i.id),
                "productId": str(i.product_id),
                "sku": i.sku,
                "productName": i.product_name,
                "quantity": i.quantity,
            }
            for i in s.items
        ],
    }
