from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from datetime import datetime
from decimal import Decimal
from uuid import UUID

from orbit.common.application import (
    Clock,
    DbQueryExecutor,
    EventBus,
    OrbitException,
    PagedList,
    Validator,
)
from orbit.common.domain import Result
from orbit.modules.catalog.public_api import CatalogPublicApi
from orbit.modules.inventory.integration_events import (
    OrderStockRejectedIntegrationEvent,
    OrderStockReservedIntegrationEvent,
)
from orbit.modules.orders.domain import (
    Customer,
    CustomerRepository,
    Order,
    OrderCancelledDomainEvent,
    OrderErrors,
    OrderLineSnapshot,
    OrderPlacedDomainEvent,
    OrderRepository,
    OrdersUnitOfWork,
)
from orbit.modules.orders.integration_events import (
    OrderCancelledIntegrationEvent,
    OrderLineItemContract,
    OrderPlacedIntegrationEvent,
)
from orbit.modules.shipments.integration_events import (
    ShipmentDeliveredIntegrationEvent,
    ShipmentDispatchedIntegrationEvent,
)
from orbit.modules.users.integration_events import (
    UserProfileUpdatedIntegrationEvent,
    UserRegisteredIntegrationEvent,
)


@dataclass(frozen=True)
class OrderItemResponse:
    id: UUID
    product_id: UUID
    sku: str
    product_name: str
    quantity: int
    unit_price: Decimal
    line_total: Decimal


@dataclass(frozen=True)
class OrderResponse:
    id: UUID
    order_number: str
    customer_id: UUID
    customer_name: str
    customer_email: str
    shipping_street: str
    shipping_city: str
    shipping_country: str
    shipping_postal_code: str
    currency: str
    total_amount: Decimal
    status: str
    carrier: str | None
    tracking_code: str | None
    rejection_reason: str | None
    cancellation_reason: str | None
    created_at_utc: datetime
    updated_at_utc: datetime
    items: list[OrderItemResponse]


@dataclass(frozen=True)
class OrdersOverviewResponse:
    total_orders: int
    pending_stock_count: int
    confirmed_count: int
    shipped_count: int
    delivered_count: int
    rejected_or_cancelled_count: int
    confirmed_revenue: Decimal


@dataclass(frozen=True)
class UpsertCustomerCommand:
    customer_id: UUID
    email: str
    first_name: str
    last_name: str


@dataclass(frozen=True)
class PlaceOrderLineRequest:
    product_id: UUID
    quantity: int


@dataclass(frozen=True)
class PlaceOrderCommand:
    customer_id: UUID
    fallback_email: str | None
    recipient_name: str | None
    shipping_street: str
    shipping_city: str
    shipping_country: str
    shipping_postal_code: str
    items: tuple[PlaceOrderLineRequest, ...]


@dataclass(frozen=True)
class CancelOrderCommand:
    order_id: UUID
    reason: str


@dataclass(frozen=True)
class GetOrdersQuery:
    customer_id: UUID | None = None
    status: str | None = None
    page: int = 1
    page_size: int = 25


class UpsertCustomerCommandHandler:
    def __init__(self, repo: CustomerRepository, clock: Clock, uow: OrdersUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: UpsertCustomerCommand) -> Result[None]:
        existing = await self._repo.get_by_id(command.customer_id)
        if existing is None:
            created = Customer.create(
                customer_id=command.customer_id,
                email=command.email,
                first_name=command.first_name,
                last_name=command.last_name,
                created_at_utc=self._clock.now_utc(),
            )
            self._repo.insert(created)
        else:
            existing.update_name(command.first_name, command.last_name)
            self._repo.update(existing)
        await self._uow.save_changes()
        return Result.success()


class PlaceOrderCommandHandler:
    def __init__(
        self,
        customer_repo: CustomerRepository,
        order_repo: OrderRepository,
        catalog_api: CatalogPublicApi,
        clock: Clock,
        uow: OrdersUnitOfWork,
    ) -> None:
        self._customer_repo = customer_repo
        self._order_repo = order_repo
        self._catalog_api = catalog_api
        self._clock = clock
        self._uow = uow

    async def handle(self, command: PlaceOrderCommand) -> Result[UUID]:
        v = (
            Validator()
            .not_empty_uuid("CustomerId", command.customer_id)
            .not_empty("ShippingStreet", command.shipping_street)
            .max_length("ShippingStreet", command.shipping_street, 250)
            .not_empty("ShippingCity", command.shipping_city)
            .max_length("ShippingCity", command.shipping_city, 100)
            .not_empty("ShippingCountry", command.shipping_country)
            .max_length("ShippingCountry", command.shipping_country, 100)
            .not_empty("ShippingPostalCode", command.shipping_postal_code)
            .max_length("ShippingPostalCode", command.shipping_postal_code, 30)
            .not_empty_collection("Items", command.items)
        )
        for idx, line in enumerate(command.items):
            v.not_empty_uuid(f"Items[{idx}].ProductId", line.product_id)
            v.greater_than(f"Items[{idx}].Quantity", line.quantity, 0)
            v.less_than_or_equal(f"Items[{idx}].Quantity", line.quantity, 10_000)

        err = v.build_error()
        if err is not None:
            return Result.failure(err)

        now = self._clock.now_utc()
        customer = await self._customer_repo.get_by_id(command.customer_id)
        if customer is None:
            if not command.fallback_email or not command.fallback_email.strip():
                return Result.failure(OrderErrors.customer_not_found(command.customer_id))
            fallback_name = (
                command.recipient_name.strip()
                if command.recipient_name and command.recipient_name.strip()
                else command.fallback_email.split("@")[0]
            )
            customer = Customer.create(
                customer_id=command.customer_id,
                email=command.fallback_email,
                first_name=fallback_name,
                last_name="",
                created_at_utc=now,
            )
            self._customer_repo.insert(customer)

        # Consolidate duplicate product lines while preserving insertion order
        consolidated: dict[UUID, int] = {}
        for line in command.items:
            consolidated[line.product_id] = consolidated.get(line.product_id, 0) + line.quantity

        products = await self._catalog_api.get_active_products_by_ids(list(consolidated.keys()))
        snapshots: list[OrderLineSnapshot] = []
        order_currency: str | None = None

        for prod_id, qty in consolidated.items():
            snap = products.get(prod_id)
            if snap is None:
                return Result.failure(OrderErrors.product_unavailable(prod_id))
            if order_currency is None:
                order_currency = snap.currency
            elif order_currency.upper() != snap.currency.upper():
                return Result.failure(OrderErrors.MIXED_CURRENCIES)
            snapshots.append(
                OrderLineSnapshot(
                    product_id=snap.product_id,
                    sku=snap.sku,
                    product_name=snap.name,
                    quantity=qty,
                    unit_price=snap.unit_price,
                )
            )

        created = Order.create(
            customer_id=customer.id,
            customer_name=customer.full_name,
            customer_email=customer.email,
            shipping_street=command.shipping_street,
            shipping_city=command.shipping_city,
            shipping_country=command.shipping_country,
            shipping_postal_code=command.shipping_postal_code,
            currency=order_currency or "USD",
            line_snapshots=snapshots,
            utc_now=now,
            recipient_name=command.recipient_name,
        )
        if created.is_failure:
            return Result.failure(created.error)

        self._order_repo.insert(created.value)
        await self._uow.save_changes()
        return Result.success(created.value.id)


class CancelOrderCommandHandler:
    def __init__(self, repo: OrderRepository, clock: Clock, uow: OrdersUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: CancelOrderCommand) -> Result[None]:
        err = (
            Validator()
            .not_empty_uuid("OrderId", command.order_id)
            .max_length("Reason", command.reason, 500)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        order = await self._repo.get_by_id(command.order_id)
        if order is None:
            return Result.failure(OrderErrors.not_found(command.order_id))

        res = order.cancel(command.reason, self._clock.now_utc())
        if res.is_failure:
            return res

        self._repo.update(order)
        await self._uow.save_changes()
        return Result.success()


class ConfirmOrderStockCommandHandler:
    def __init__(self, repo: OrderRepository, clock: Clock, uow: OrdersUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, order_id: UUID) -> Result[None]:
        order = await self._repo.get_by_id(order_id)
        if order is None:
            return Result.success()
        order.confirm_stock(self._clock.now_utc())
        self._repo.update(order)
        await self._uow.save_changes()
        return Result.success()


class RejectOrderStockCommandHandler:
    def __init__(self, repo: OrderRepository, clock: Clock, uow: OrdersUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, order_id: UUID, reason: str) -> Result[None]:
        order = await self._repo.get_by_id(order_id)
        if order is None:
            return Result.success()
        order.reject_no_stock(reason, self._clock.now_utc())
        self._repo.update(order)
        await self._uow.save_changes()
        return Result.success()


class MarkOrderShippedCommandHandler:
    def __init__(self, repo: OrderRepository, clock: Clock, uow: OrdersUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, order_id: UUID, carrier: str, tracking_code: str) -> Result[None]:
        order = await self._repo.get_by_id(order_id)
        if order is None:
            return Result.success()
        order.mark_shipped(carrier, tracking_code, self._clock.now_utc())
        self._repo.update(order)
        await self._uow.save_changes()
        return Result.success()


class MarkOrderDeliveredCommandHandler:
    def __init__(self, repo: OrderRepository, clock: Clock, uow: OrdersUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, order_id: UUID) -> Result[None]:
        order = await self._repo.get_by_id(order_id)
        if order is None:
            return Result.success()
        order.mark_delivered(self._clock.now_utc())
        self._repo.update(order)
        await self._uow.save_changes()
        return Result.success()


class OrderPlacedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: OrderPlacedDomainEvent) -> None:
        items = tuple(
            OrderLineItemContract(i.product_id, i.sku, i.product_name, i.quantity, i.unit_price)
            for i in ev.items
        )
        await self._event_bus.publish(
            OrderPlacedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                order_id=ev.order_id,
                order_number=ev.order_number,
                customer_id=ev.customer_id,
                customer_name=ev.customer_name,
                customer_email=ev.customer_email,
                shipping_street=ev.shipping_street,
                shipping_city=ev.shipping_city,
                shipping_country=ev.shipping_country,
                shipping_postal_code=ev.shipping_postal_code,
                items=items,
            )
        )


class OrderCancelledDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: OrderCancelledDomainEvent) -> None:
        await self._event_bus.publish(
            OrderCancelledIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                order_id=ev.order_id,
                order_number=ev.order_number,
                reason=ev.reason,
            )
        )


class UserRegisteredIntegrationEventHandler:
    def __init__(self, handler: UpsertCustomerCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: UserRegisteredIntegrationEvent) -> None:
        res = await self._handler.handle(
            UpsertCustomerCommand(
                customer_id=ev.user_id,
                email=ev.email,
                first_name=ev.first_name,
                last_name=ev.last_name,
            )
        )
        if res.is_failure:
            raise OrbitException("UpsertCustomerCommand", res.error)


class UserProfileUpdatedIntegrationEventHandler:
    def __init__(self, repo: CustomerRepository, uow: OrdersUnitOfWork) -> None:
        self._repo = repo
        self._uow = uow

    async def handle(self, ev: UserProfileUpdatedIntegrationEvent) -> None:
        existing = await self._repo.get_by_id(ev.user_id)
        if existing is None:
            return
        existing.update_name(ev.first_name, ev.last_name)
        self._repo.update(existing)
        await self._uow.save_changes()


class OrderStockReservedIntegrationEventHandler:
    def __init__(self, handler: ConfirmOrderStockCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderStockReservedIntegrationEvent) -> None:
        res = await self._handler.handle(ev.order_id)
        if res.is_failure:
            raise OrbitException("ConfirmOrderStockCommand", res.error)


class OrderStockRejectedIntegrationEventHandler:
    def __init__(self, handler: RejectOrderStockCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderStockRejectedIntegrationEvent) -> None:
        res = await self._handler.handle(ev.order_id, ev.reason)
        if res.is_failure:
            raise OrbitException("RejectOrderStockCommand", res.error)


class ShipmentDispatchedIntegrationEventHandler:
    def __init__(self, handler: MarkOrderShippedCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: ShipmentDispatchedIntegrationEvent) -> None:
        res = await self._handler.handle(ev.order_id, ev.carrier, ev.tracking_code)
        if res.is_failure:
            raise OrbitException("MarkOrderShippedCommand", res.error)


class ShipmentDeliveredIntegrationEventHandler:
    def __init__(self, handler: MarkOrderDeliveredCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: ShipmentDeliveredIntegrationEvent) -> None:
        res = await self._handler.handle(ev.order_id)
        if res.is_failure:
            raise OrbitException("MarkOrderDeliveredCommand", res.error)


def _map_order_head(h: dict[str, object], items: list[OrderItemResponse]) -> OrderResponse:
    return OrderResponse(
        id=h["id"],  # type: ignore[arg-type]
        order_number=str(h["order_number"]),
        customer_id=h["customer_id"],  # type: ignore[arg-type]
        customer_name=str(h["customer_name"]),
        customer_email=str(h["customer_email"]),
        shipping_street=str(h["shipping_street"]),
        shipping_city=str(h["shipping_city"]),
        shipping_country=str(h["shipping_country"]),
        shipping_postal_code=str(h["shipping_postal_code"]),
        currency=str(h["currency"]),
        total_amount=Decimal(str(h["total_amount"])),
        status=str(h["status"]),
        carrier=str(h["carrier"]) if h["carrier"] is not None else None,
        tracking_code=str(h["tracking_code"]) if h["tracking_code"] is not None else None,
        rejection_reason=str(h["rejection_reason"]) if h["rejection_reason"] is not None else None,
        cancellation_reason=str(h["cancellation_reason"]) if h["cancellation_reason"] is not None else None,
        created_at_utc=h["created_at_utc"],  # type: ignore[arg-type]
        updated_at_utc=h["updated_at_utc"],  # type: ignore[arg-type]
        items=items,
    )


class GetOrderByIdQueryHandler:
    _HEAD_SQL = """
        SELECT
            o.id,
            o.order_number,
            o.customer_id,
            o.customer_name,
            o.customer_email,
            o.shipping_street,
            o.shipping_city,
            o.shipping_country,
            o.shipping_postal_code,
            o.currency,
            o.total_amount,
            o.status,
            o.carrier,
            o.tracking_code,
            o.rejection_reason,
            o.cancellation_reason,
            o.created_at_utc,
            o.updated_at_utc
        FROM orders.orders o
        WHERE o.id = %s
    """
    _ITEMS_SQL = """
        SELECT
            oi.id,
            oi.product_id,
            oi.sku,
            oi.product_name,
            oi.quantity,
            oi.unit_price,
            oi.line_total
        FROM orders.order_items oi
        WHERE oi.order_id = %s
        ORDER BY oi.sku ASC
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, order_id: UUID) -> Result[OrderResponse]:
        head = await self._db.fetch_one(self._HEAD_SQL, (order_id,))
        if head is None:
            return Result.failure(OrderErrors.not_found(order_id))
        item_rows = await self._db.fetch_all(self._ITEMS_SQL, (order_id,))
        items = [
            OrderItemResponse(
                id=r["id"],
                product_id=r["product_id"],
                sku=str(r["sku"]),
                product_name=str(r["product_name"]),
                quantity=int(r["quantity"]),
                unit_price=Decimal(str(r["unit_price"])),
                line_total=Decimal(str(r["line_total"])),
            )
            for r in item_rows
        ]
        return Result.success(_map_order_head(head, items))


class GetOrdersQueryHandler:
    _COUNT_SQL = """
        SELECT COUNT(*)::int AS cnt
        FROM orders.orders o
        WHERE (%s::uuid IS NULL OR o.customer_id = %s::uuid)
          AND (%s::text IS NULL OR o.status = %s::text)
    """
    _HEADS_SQL = """
        SELECT
            o.id,
            o.order_number,
            o.customer_id,
            o.customer_name,
            o.customer_email,
            o.shipping_street,
            o.shipping_city,
            o.shipping_country,
            o.shipping_postal_code,
            o.currency,
            o.total_amount,
            o.status,
            o.carrier,
            o.tracking_code,
            o.rejection_reason,
            o.cancellation_reason,
            o.created_at_utc,
            o.updated_at_utc
        FROM orders.orders o
        WHERE (%s::uuid IS NULL OR o.customer_id = %s::uuid)
          AND (%s::text IS NULL OR o.status = %s::text)
        ORDER BY o.created_at_utc DESC
        LIMIT %s OFFSET %s
    """
    _ITEMS_SQL = """
        SELECT
            oi.order_id,
            oi.id,
            oi.product_id,
            oi.sku,
            oi.product_name,
            oi.quantity,
            oi.unit_price,
            oi.line_total
        FROM orders.order_items oi
        WHERE oi.order_id = ANY(%s)
        ORDER BY oi.sku ASC
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, query: GetOrdersQuery) -> Result[PagedList[OrderResponse]]:
        page = max(1, query.page)
        page_size = min(100, max(1, query.page_size))
        offset = (page - 1) * page_size
        status = query.status.strip() if query.status and query.status.strip() else None

        filter_params = (query.customer_id, query.customer_id, status, status)
        total = int(await self._db.fetch_val(self._COUNT_SQL, filter_params) or 0)
        heads = await self._db.fetch_all(self._HEADS_SQL, (*filter_params, page_size, offset))
        if not heads:
            return Result.success(PagedList(items=[], page=page, page_size=page_size, total_count=total))

        order_ids = [h["id"] for h in heads]
        item_rows = await self._db.fetch_all(self._ITEMS_SQL, (order_ids,))
        items_by_order: dict[UUID, list[OrderItemResponse]] = {}
        for r in item_rows:
            items_by_order.setdefault(r["order_id"], []).append(
                OrderItemResponse(
                    id=r["id"],
                    product_id=r["product_id"],
                    sku=str(r["sku"]),
                    product_name=str(r["product_name"]),
                    quantity=int(r["quantity"]),
                    unit_price=Decimal(str(r["unit_price"])),
                    line_total=Decimal(str(r["line_total"])),
                )
            )

        responses = [_map_order_head(h, items_by_order.get(h["id"], [])) for h in heads]
        return Result.success(PagedList(items=responses, page=page, page_size=page_size, total_count=total))


class GetOrdersOverviewQueryHandler:
    _SQL = """
        SELECT
            COUNT(*)::int AS total_orders,
            COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS pending_stock_count,
            COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS confirmed_count,
            COUNT(*) FILTER (WHERE status = 'Shipped')::int AS shipped_count,
            COUNT(*) FILTER (WHERE status = 'Delivered')::int AS delivered_count,
            COUNT(*) FILTER (WHERE status IN ('StockRejected', 'Cancelled'))::int AS rejected_or_cancelled_count,
            COALESCE(
                SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')),
                0
            ) AS confirmed_revenue
        FROM orders.orders
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self) -> Result[OrdersOverviewResponse]:
        row = await self._db.fetch_one(self._SQL)
        if row is None:
            return Result.success(OrdersOverviewResponse(0, 0, 0, 0, 0, 0, Decimal("0")))
        return Result.success(
            OrdersOverviewResponse(
                total_orders=int(row["total_orders"]),
                pending_stock_count=int(row["pending_stock_count"]),
                confirmed_count=int(row["confirmed_count"]),
                shipped_count=int(row["shipped_count"]),
                delivered_count=int(row["delivered_count"]),
                rejected_or_cancelled_count=int(row["rejected_or_cancelled_count"]),
                confirmed_revenue=Decimal(str(row["confirmed_revenue"])),
            )
        )


@dataclass(frozen=True)
class OrdersApplication:
    place_order: Callable[[PlaceOrderCommand], Awaitable[Result[UUID]]]
    cancel_order: Callable[[CancelOrderCommand], Awaitable[Result[None]]]
    get_order_by_id: Callable[[UUID], Awaitable[Result[OrderResponse]]]
    get_orders: Callable[[GetOrdersQuery], Awaitable[Result[PagedList[OrderResponse]]]]
    get_overview: Callable[[], Awaitable[Result[OrdersOverviewResponse]]]
