from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.application import PagedList
from modular_monolith.common.domain import Result
from modular_monolith.modules.orders.features.cancel_order import (
    CancelOrderCommand,
)
from modular_monolith.modules.orders.features.get_order_by_id import (
    OrderResponse,
)
from modular_monolith.modules.orders.features.get_orders import GetOrdersQuery
from modular_monolith.modules.orders.features.get_orders_overview import (
    OrdersOverviewResponse,
)
from modular_monolith.modules.orders.features.place_order import (
    PlaceOrderCommand,
)


@dataclass(frozen=True)
class OrdersApplication:
    place_order: Callable[[PlaceOrderCommand], Awaitable[Result[UUID]]]
    cancel_order: Callable[[CancelOrderCommand], Awaitable[Result[None]]]
    get_order_by_id: Callable[[UUID, UUID | None], Awaitable[Result[OrderResponse]]]
    get_orders: Callable[[GetOrdersQuery], Awaitable[Result[PagedList[OrderResponse]]]]
    get_overview: Callable[[UUID | None], Awaitable[Result[OrdersOverviewResponse]]]
