from __future__ import annotations

from collections.abc import Sequence
from datetime import datetime
from decimal import Decimal
from uuid import UUID

from modular_monolith.common.domain import Entity, Result, new_uuid
from modular_monolith.modules.orders.domain.orders.order_cancelled_domain_event import OrderCancelledDomainEvent
from modular_monolith.modules.orders.domain.orders.order_errors import OrderErrors
from modular_monolith.modules.orders.domain.orders.order_item import OrderItem
from modular_monolith.modules.orders.domain.orders.order_line_snapshot import OrderLineSnapshot
from modular_monolith.modules.orders.domain.orders.order_placed_domain_event import OrderPlacedDomainEvent
from modular_monolith.modules.orders.domain.orders.order_status import OrderStatus


def _round_money(val: Decimal) -> Decimal:
    return val.quantize(Decimal("0.01"))


MAX_AMOUNT = Decimal("9999999999999999.99")
"""The largest line total or order total the numeric(18,2) columns hold."""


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
        idempotency_key: str | None = None,
        fulfilment_started_at_utc: datetime | None = None,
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
        self.idempotency_key = idempotency_key
        self.fulfilment_started_at_utc = fulfilment_started_at_utc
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
        idempotency_key: str | None = None,
    ) -> Result[Order]:
        if not line_snapshots:
            return Result.failure(OrderErrors.EMPTY_ITEMS)

        order_id = new_uuid()
        short_token = order_id.hex[-12:].upper()
        order_number = f"ORD-{utc_now:%Y%m%d}-{short_token}"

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
            # Every line total and the order total must fit the numeric(18,2) column.
            if oi.line_total > MAX_AMOUNT:
                return Result.failure(OrderErrors.AMOUNT_TOO_LARGE)
            items.append(oi)
            total += oi.line_total
        if _round_money(total) > MAX_AMOUNT:
            return Result.failure(OrderErrors.AMOUNT_TOO_LARGE)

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
            idempotency_key=idempotency_key.strip() if idempotency_key and idempotency_key.strip() else None,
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
        """Asks for the order to be cancelled. The order only becomes Cancelled once Shipments accepts the
        cancellation (``confirm_cancellation``): Orders hears about picking asynchronously, so only Shipments can tell
        that the warehouse has not started on the order."""
        if self.status == OrderStatus.CANCELLATION_PENDING:
            return Result.success()
        if self.status not in (OrderStatus.PENDING_STOCK, OrderStatus.CONFIRMED):
            return Result.failure(OrderErrors.cannot_cancel_in_status(self.status))
        if self.fulfilment_started_at_utc is not None:
            return Result.failure(OrderErrors.FULFILMENT_STARTED)
        clean_reason = reason.strip() if reason and reason.strip() else "Customer requested cancellation"
        self.status = OrderStatus.CANCELLATION_PENDING
        self.cancellation_reason = clean_reason
        self.updated_at_utc = utc_now
        self._raise(OrderCancelledDomainEvent(order_id=self.id, order_number=self.order_number, reason=clean_reason))
        return Result.success()

    def confirm_cancellation(self, utc_now: datetime) -> None:
        """Completes a cancellation Shipments accepted: no shipment for the order will be picked."""
        if self.status != OrderStatus.CANCELLATION_PENDING:
            return
        self.status = OrderStatus.CANCELLED
        self.updated_at_utc = utc_now

    def mark_fulfilment_started(self, utc_now: datetime) -> None:
        """The warehouse started picking: from here on the stock is leaving, so cancelling is refused."""
        if self.fulfilment_started_at_utc is not None:
            return
        # PendingStock is accepted: a shipment only exists after stock was reserved, so this event
        # can overtake order-stock-reserved and the order must stop being cancellable all the same.
        # A pending cancellation lost the race with the warehouse: Shipments refused it and the order goes on.
        if self.status == OrderStatus.CANCELLATION_PENDING:
            self.status = OrderStatus.CONFIRMED
            self.cancellation_reason = None
        elif self.status not in (OrderStatus.PENDING_STOCK, OrderStatus.CONFIRMED):
            return
        self.fulfilment_started_at_utc = utc_now
        self.updated_at_utc = utc_now

    def mark_shipped(self, carrier: str, tracking_code: str, utc_now: datetime) -> None:
        if self.status in (OrderStatus.CANCELLED, OrderStatus.STOCK_REJECTED, OrderStatus.SHIPPED):
            return
        if self.status == OrderStatus.DELIVERED:
            # Delivered was handled before dispatched: keep the status, but take the carrier and
            # tracking code the order would otherwise never get. A redelivery finds them set.
            if self.carrier is None:
                self.carrier = carrier
                self.tracking_code = tracking_code
                self.updated_at_utc = utc_now
            return
        # A dispatch while a cancellation is pending means Shipments refused it.
        self.status = OrderStatus.SHIPPED
        self.cancellation_reason = None
        self.carrier = carrier
        self.tracking_code = tracking_code
        self.updated_at_utc = utc_now

    def mark_delivered(self, utc_now: datetime) -> None:
        # PendingStock is accepted: delivered can overtake both order-stock-reserved and dispatched,
        # and ignoring it would leave the order Shipped for good.
        if self.status not in (
            OrderStatus.PENDING_STOCK,
            OrderStatus.CONFIRMED,
            OrderStatus.SHIPPED,
            OrderStatus.CANCELLATION_PENDING,
        ):
            return
        self.status = OrderStatus.DELIVERED
        self.cancellation_reason = None
        self.updated_at_utc = utc_now
