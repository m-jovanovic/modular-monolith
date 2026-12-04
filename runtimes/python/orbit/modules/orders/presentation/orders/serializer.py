from __future__ import annotations

from typing import Any

from orbit.common.presentation import format_utc, to_money
from orbit.modules.orders.application import OrderResponse


def serialize_order(o: OrderResponse) -> dict[str, Any]:
    return {
        "id": str(o.id),
        "orderNumber": o.order_number,
        "customerId": str(o.customer_id),
        "customerName": o.customer_name,
        "customerEmail": o.customer_email,
        "shippingStreet": o.shipping_street,
        "shippingCity": o.shipping_city,
        "shippingCountry": o.shipping_country,
        "shippingPostalCode": o.shipping_postal_code,
        "currency": o.currency,
        "totalAmount": to_money(o.total_amount),
        "status": o.status,
        "carrier": o.carrier,
        "trackingCode": o.tracking_code,
        "rejectionReason": o.rejection_reason,
        "cancellationReason": o.cancellation_reason,
        "createdAtUtc": format_utc(o.created_at_utc),
        "updatedAtUtc": format_utc(o.updated_at_utc),
        "items": [
            {
                "id": str(i.id),
                "productId": str(i.product_id),
                "sku": i.sku,
                "productName": i.product_name,
                "quantity": i.quantity,
                "unitPrice": to_money(i.unit_price),
                "lineTotal": to_money(i.line_total),
            }
            for i in o.items
        ],
    }
