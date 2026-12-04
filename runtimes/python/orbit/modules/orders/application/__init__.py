from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from orbit.common.application import PagedList
from orbit.common.domain import Result
from orbit.modules.orders.application.abstractions import OrdersUnitOfWork
from orbit.modules.orders.application.customers import (
    UpsertCustomerCommand,
    UpsertCustomerCommandHandler,
    UserProfileUpdatedIntegrationEventHandler,
    UserRegisteredIntegrationEventHandler,
)
from orbit.modules.orders.application.orders import (
    CancelOrderCommand,
    CancelOrderCommandHandler,
    ConfirmOrderStockCommand,
    ConfirmOrderStockCommandHandler,
    GetOrderByIdQuery,
    GetOrderByIdQueryHandler,
    GetOrdersOverviewQuery,
    GetOrdersOverviewQueryHandler,
    GetOrdersQuery,
    GetOrdersQueryHandler,
    MarkOrderDeliveredCommand,
    MarkOrderDeliveredCommandHandler,
    MarkOrderShippedCommand,
    MarkOrderShippedCommandHandler,
    OrderCancelledDomainEventHandler,
    OrderItemResponse,
    OrderPlacedDomainEventHandler,
    OrderResponse,
    OrdersOverviewResponse,
    OrderStockRejectedIntegrationEventHandler,
    OrderStockReservedIntegrationEventHandler,
    PlaceOrderCommand,
    PlaceOrderCommandHandler,
    PlaceOrderLineRequest,
    RejectOrderStockCommand,
    RejectOrderStockCommandHandler,
    ShipmentDeliveredIntegrationEventHandler,
    ShipmentDispatchedIntegrationEventHandler,
)


@dataclass(frozen=True)
class OrdersApplication:
    place_order: Callable[[PlaceOrderCommand], Awaitable[Result[UUID]]]
    cancel_order: Callable[[CancelOrderCommand], Awaitable[Result[None]]]
    get_order_by_id: Callable[[UUID, UUID | None], Awaitable[Result[OrderResponse]]]
    get_orders: Callable[[GetOrdersQuery], Awaitable[Result[PagedList[OrderResponse]]]]
    get_overview: Callable[[UUID | None], Awaitable[Result[OrdersOverviewResponse]]]


__all__ = [
    "CancelOrderCommand",
    "CancelOrderCommandHandler",
    "ConfirmOrderStockCommand",
    "ConfirmOrderStockCommandHandler",
    "GetOrderByIdQuery",
    "GetOrderByIdQueryHandler",
    "GetOrdersOverviewQuery",
    "GetOrdersOverviewQueryHandler",
    "GetOrdersQuery",
    "GetOrdersQueryHandler",
    "MarkOrderDeliveredCommand",
    "MarkOrderDeliveredCommandHandler",
    "MarkOrderShippedCommand",
    "MarkOrderShippedCommandHandler",
    "OrderCancelledDomainEventHandler",
    "OrderItemResponse",
    "OrderPlacedDomainEventHandler",
    "OrderResponse",
    "OrderStockRejectedIntegrationEventHandler",
    "OrderStockReservedIntegrationEventHandler",
    "OrdersApplication",
    "OrdersOverviewResponse",
    "OrdersUnitOfWork",
    "PlaceOrderCommand",
    "PlaceOrderCommandHandler",
    "PlaceOrderLineRequest",
    "RejectOrderStockCommand",
    "RejectOrderStockCommandHandler",
    "ShipmentDeliveredIntegrationEventHandler",
    "ShipmentDispatchedIntegrationEventHandler",
    "UpsertCustomerCommand",
    "UpsertCustomerCommandHandler",
    "UserProfileUpdatedIntegrationEventHandler",
    "UserRegisteredIntegrationEventHandler",
]
