from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass
from datetime import datetime
from decimal import Decimal
from enum import StrEnum
from typing import Protocol
from uuid import UUID, uuid4

from orbit.common.domain import DomainEvent, Entity, Error, Result


def _round_money(val: Decimal) -> Decimal:
    return val.quantize(Decimal("0.01"))


class OrderStatus(StrEnum):
    PENDING_STOCK = "PendingStock"
    CONFIRMED = "Confirmed"
    SHIPPED = "Shipped"
    DELIVERED = "Delivered"
    STOCK_REJECTED = "StockRejected"
    CANCELLED = "Cancelled"


@dataclass(frozen=True)
class OrderLineSnapshot:
    product_id: UUID
    sku: str
    product_name: str
    quantity: int
    unit_price: Decimal


@dataclass(frozen=True)
class OrderPlacedDomainEvent(DomainEvent):
    order_id: UUID
    order_number: str
    customer_id: UUID
    customer_name: str
    customer_email: str
    shipping_street: str
    shipping_city: str
    shipping_country: str
    shipping_postal_code: str
    items: tuple[OrderLineSnapshot, ...]


@dataclass(frozen=True)
class OrderCancelledDomainEvent(DomainEvent):
    order_id: UUID
    order_number: str
    reason: str


class OrderErrors:
    EMPTY_ITEMS = Error.problem("Orders.EmptyItems", "An order must contain at least one line item.")
    MIXED_CURRENCIES = Error.problem(
        "Orders.MixedCurrencies",
        "All items in an order must share the same currency.",
    )

    @staticmethod
    def not_found(order_id: UUID) -> Error:
        return Error.not_found("Orders.NotFound", f"Order '{order_id}' was not found.")

    @staticmethod
    def customer_not_found(customer_id: UUID) -> Error:
        return Error.not_found(
            "Orders.CustomerNotFound",
            f"Customer '{customer_id}' has not been registered in Orders.",
        )

    @staticmethod
    def product_unavailable(product_id: UUID) -> Error:
        return Error.problem(
            "Orders.ProductUnavailable",
            f"Product '{product_id}' is not active in the catalog.",
        )

    @staticmethod
    def cannot_cancel_in_status(status: OrderStatus) -> Error:
        return Error.conflict(
            "Orders.CannotCancel",
            f"Order in status '{status}' cannot be cancelled.",
        )


class Customer(Entity):
    def __init__(
        self,
        customer_id: UUID,
        email: str,
        first_name: str,
        last_name: str,
        created_at_utc: datetime,
    ) -> None:
        super().__init__()
        self.id = customer_id
        self.email = email
        self.first_name = first_name
        self.last_name = last_name
        self.created_at_utc = created_at_utc

    @property
    def full_name(self) -> str:
        return f"{self.first_name} {self.last_name}".strip()

    @staticmethod
    def create(
        customer_id: UUID,
        email: str,
        first_name: str,
        last_name: str,
        created_at_utc: datetime,
    ) -> Customer:
        return Customer(
            customer_id=customer_id,
            email=email.strip().lower(),
            first_name=first_name.strip(),
            last_name=last_name.strip(),
            created_at_utc=created_at_utc,
        )

    def update_name(self, first_name: str, last_name: str) -> None:
        self.first_name = first_name.strip()
        self.last_name = last_name.strip()


@dataclass(frozen=True)
class OrderItem:
    id: UUID
    order_id: UUID
    product_id: UUID
    sku: str
    product_name: str
    quantity: int
    unit_price: Decimal
    line_total: Decimal

    @staticmethod
    def create(
        order_id: UUID,
        product_id: UUID,
        sku: str,
        product_name: str,
        quantity: int,
        unit_price: Decimal,
    ) -> OrderItem:
        return OrderItem(
            id=uuid4(),
            order_id=order_id,
            product_id=product_id,
            sku=sku,
            product_name=product_name,
            quantity=quantity,
            unit_price=unit_price,
            line_total=_round_money(unit_price * quantity),
        )


class Order(Entity):
    def __init__(
        self,
        order_id: UUID,
        order_number: str,
        customer_id: UUID,
        customer_name: str,
        customer_email: str,
        shipping_street: str,
        shipping_city: str,
        shipping_country: str,
        shipping_postal_code: str,
        currency: str,
        total_amount: Decimal,
        status: OrderStatus,
        carrier: str | None,
        tracking_code: str | None,
        rejection_reason: str | None,
        cancellation_reason: str | None,
        created_at_utc: datetime,
        updated_at_utc: datetime,
        items: list[OrderItem],
    ) -> None:
        super().__init__()
        self.id = order_id
        self.order_number = order_number
        self.customer_id = customer_id
        self.customer_name = customer_name
        self.customer_email = customer_email
        self.shipping_street = shipping_street
        self.shipping_city = shipping_city
        self.shipping_country = shipping_country
        self.shipping_postal_code = shipping_postal_code
        self.currency = currency
        self.total_amount = total_amount
        self.status = status
        self.carrier = carrier
        self.tracking_code = tracking_code
        self.rejection_reason = rejection_reason
        self.cancellation_reason = cancellation_reason
        self.created_at_utc = created_at_utc
        self.updated_at_utc = updated_at_utc
        self._items = list(items)

    @property
    def items(self) -> tuple[OrderItem, ...]:
        return tuple(self._items)

    @staticmethod
    def create(
        customer_id: UUID,
        customer_name: str,
        customer_email: str,
        shipping_street: str,
        shipping_city: str,
        shipping_country: str,
        shipping_postal_code: str,
        currency: str,
        line_snapshots: Sequence[OrderLineSnapshot],
        utc_now: datetime,
        recipient_name: str | None = None,
    ) -> Result[Order]:
        if not line_snapshots:
            return Result.failure(OrderErrors.EMPTY_ITEMS)

        order_id = uuid4()
        short_token = order_id.hex[:8].upper()
        order_number = f"ORB-{utc_now:%Y%m%d}-{short_token}"

        items: list[OrderItem] = []
        total = Decimal("0.00")
        for snap in line_snapshots:
            oi = OrderItem.create(
                order_id=order_id,
                product_id=snap.product_id,
                sku=snap.sku,
                product_name=snap.product_name,
                quantity=snap.quantity,
                unit_price=snap.unit_price,
            )
            items.append(oi)
            total += oi.line_total

        clean_customer_name = customer_name.strip()
        resolved_recipient = (
            recipient_name.strip() if recipient_name and recipient_name.strip() else clean_customer_name
        )

        order = Order(
            order_id=order_id,
            order_number=order_number,
            customer_id=customer_id,
            customer_name=clean_customer_name,
            customer_email=customer_email.strip().lower(),
            shipping_street=shipping_street.strip(),
            shipping_city=shipping_city.strip(),
            shipping_country=shipping_country.strip(),
            shipping_postal_code=shipping_postal_code.strip(),
            currency=currency.strip().upper(),
            total_amount=_round_money(total),
            status=OrderStatus.PENDING_STOCK,
            carrier=None,
            tracking_code=None,
            rejection_reason=None,
            cancellation_reason=None,
            created_at_utc=utc_now,
            updated_at_utc=utc_now,
            items=items,
        )
        order._raise(
            OrderPlacedDomainEvent(
                order_id=order.id,
                order_number=order.order_number,
                customer_id=order.customer_id,
                customer_name=resolved_recipient,
                customer_email=order.customer_email,
                shipping_street=order.shipping_street,
                shipping_city=order.shipping_city,
                shipping_country=order.shipping_country,
                shipping_postal_code=order.shipping_postal_code,
                items=tuple(line_snapshots),
            )
        )
        return Result.success(order)

    def confirm_stock(self, utc_now: datetime) -> None:
        if self.status != OrderStatus.PENDING_STOCK:
            return
        self.status = OrderStatus.CONFIRMED
        self.updated_at_utc = utc_now

    def reject_no_stock(self, reason: str, utc_now: datetime) -> None:
        if self.status != OrderStatus.PENDING_STOCK:
            return
        self.status = OrderStatus.STOCK_REJECTED
        self.rejection_reason = reason
        self.updated_at_utc = utc_now

    def cancel(self, reason: str, utc_now: datetime) -> Result[None]:
        if self.status not in (OrderStatus.PENDING_STOCK, OrderStatus.CONFIRMED):
            return Result.failure(OrderErrors.cannot_cancel_in_status(self.status))
        clean_reason = reason.strip() if reason and reason.strip() else "Customer requested cancellation"
        self.status = OrderStatus.CANCELLED
        self.cancellation_reason = clean_reason
        self.updated_at_utc = utc_now
        self._raise(OrderCancelledDomainEvent(order_id=self.id, order_number=self.order_number, reason=clean_reason))
        return Result.success()

    def mark_shipped(self, carrier: str, tracking_code: str, utc_now: datetime) -> None:
        if self.status in (OrderStatus.CANCELLED, OrderStatus.STOCK_REJECTED, OrderStatus.DELIVERED):
            return
        self.status = OrderStatus.SHIPPED
        self.carrier = carrier
        self.tracking_code = tracking_code
        self.updated_at_utc = utc_now

    def mark_delivered(self, utc_now: datetime) -> None:
        if self.status not in (OrderStatus.SHIPPED, OrderStatus.CONFIRMED):
            return
        self.status = OrderStatus.DELIVERED
        self.updated_at_utc = utc_now


class CustomerRepository(Protocol):
    async def get_by_id(self, customer_id: UUID) -> Customer | None: ...
    def insert(self, customer: Customer) -> None: ...
    def update(self, customer: Customer) -> None: ...


class OrderRepository(Protocol):
    async def get_by_id(self, order_id: UUID) -> Order | None: ...
    def insert(self, order: Order) -> None: ...
    def update(self, order: Order) -> None: ...


class OrdersUnitOfWork(Protocol):
    async def save_changes(self) -> int: ...
