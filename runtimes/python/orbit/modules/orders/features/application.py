from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from orbit.common.application import PagedList
from orbit.common.domain import Result
from orbit.modules.orders.features.cancel_order import (
    CancelOrderCommand,
)
from orbit.modules.orders.features.get_order_by_id import (
    OrderResponse,
)
from orbit.modules.orders.features.get_orders import GetOrdersQuery
from orbit.modules.orders.features.get_orders_overview import (
    OrdersOverviewResponse,
)
from orbit.modules.orders.features.place_order import (
    PlaceOrderCommand,
)


@dataclass(frozen=True)
class OrdersApplication:
    place_order: Callable[[PlaceOrderCommand], Awaitable[Result[UUID]]]
    cancel_order: Callable[[CancelOrderCommand], Awaitable[Result[None]]]
    get_order_by_id: Callable[[UUID, UUID | None], Awaitable[Result[OrderResponse]]]
    get_orders: Callable[[GetOrdersQuery], Awaitable[Result[PagedList[OrderResponse]]]]
    get_overview: Callable[[UUID | None], Awaitable[Result[OrdersOverviewResponse]]]
