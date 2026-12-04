from __future__ import annotations

from fastapi import APIRouter

from orbit.modules.orders.application import OrdersApplication
from orbit.modules.orders.presentation.orders import (
    CancelOrderRequest,
    OrderLineItemInput,
    PlaceOrderRequest,
    register_cancel_order_endpoint,
    register_get_order_by_id_endpoint,
    register_get_orders_endpoint,
    register_get_orders_overview_endpoint,
    register_place_order_endpoint,
)


def create_orders_router(app_service: OrdersApplication) -> APIRouter:
    router = APIRouter(tags=["Orders"])
    register_place_order_endpoint(router, app_service)
    register_get_orders_endpoint(router, app_service)
    register_get_orders_overview_endpoint(router, app_service)
    register_get_order_by_id_endpoint(router, app_service)
    register_cancel_order_endpoint(router, app_service)
    return router


__all__ = [
    "CancelOrderRequest",
    "OrderLineItemInput",
    "PlaceOrderRequest",
    "create_orders_router",
]
