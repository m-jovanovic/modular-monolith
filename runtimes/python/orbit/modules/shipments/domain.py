from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass
from datetime import datetime
from enum import StrEnum
from typing import Protocol
from uuid import UUID, uuid4

from orbit.common.domain import DomainEvent, Entity, Error, Result


class ShipmentStatus(StrEnum):
    PENDING = "Pending"
    PICKING = "Picking"
    PACKED = "Packed"
    DISPATCHED = "Dispatched"
    DELIVERED = "Delivered"
    CANCELLED = "Cancelled"


@dataclass(frozen=True)
class ShipmentItemInput:
    product_id: UUID
    sku: str
    product_name: str
    quantity: int


@dataclass(frozen=True)
class ShipmentDispatchedDomainEvent(DomainEvent):
    shipment_id: UUID
    shipment_number: str
    order_id: UUID
    carrier: str
    tracking_code: str


@dataclass(frozen=True)
class ShipmentDeliveredDomainEvent(DomainEvent):
    shipment_id: UUID
    shipment_number: str
    order_id: UUID
    delivered_at_utc: datetime


class ShipmentErrors:
    @staticmethod
    def not_found(shipment_id: UUID) -> Error:
        return Error.not_found("Shipments.NotFound", f"Shipment '{shipment_id}' was not found.")

    @staticmethod
    def invalid_transition(current: ShipmentStatus, action: str) -> Error:
        return Error.conflict(
            "Shipments.InvalidTransition",
            f"Cannot perform '{action}' when shipment is in status '{current}'.",
        )


@dataclass(frozen=True)
class ShipmentItem:
    id: UUID
    shipment_id: UUID
    product_id: UUID
    sku: str
    product_name: str
    quantity: int

    @staticmethod
    def create(
        shipment_id: UUID,
        product_id: UUID,
        sku: str,
        product_name: str,
        quantity: int,
    ) -> ShipmentItem:
        return ShipmentItem(
            id=uuid4(),
            shipment_id=shipment_id,
            product_id=product_id,
            sku=sku,
            product_name=product_name,
            quantity=quantity,
        )


class Shipment(Entity):
    def __init__(
        self,
        shipment_id: UUID,
        shipment_number: str,
        order_id: UUID,
        order_number: str,
        recipient_name: str,
        shipping_street: str,
        shipping_city: str,
        shipping_country: str,
        shipping_postal_code: str,
        status: ShipmentStatus,
        carrier: str | None,
        tracking_code: str | None,
        created_at_utc: datetime,
        updated_at_utc: datetime,
        dispatched_at_utc: datetime | None,
        delivered_at_utc: datetime | None,
        items: list[ShipmentItem],
    ) -> None:
        super().__init__()
        self.id = shipment_id
        self.shipment_number = shipment_number
        self.order_id = order_id
        self.order_number = order_number
        self.recipient_name = recipient_name
        self.shipping_street = shipping_street
        self.shipping_city = shipping_city
        self.shipping_country = shipping_country
        self.shipping_postal_code = shipping_postal_code
        self.status = status
        self.carrier = carrier
        self.tracking_code = tracking_code
        self.created_at_utc = created_at_utc
        self.updated_at_utc = updated_at_utc
        self.dispatched_at_utc = dispatched_at_utc
        self.delivered_at_utc = delivered_at_utc
        self._items = list(items)

    @property
    def items(self) -> tuple[ShipmentItem, ...]:
        return tuple(self._items)

    @staticmethod
    def create(
        order_id: UUID,
        order_number: str,
        recipient_name: str,
        shipping_street: str,
        shipping_city: str,
        shipping_country: str,
        shipping_postal_code: str,
        items: Sequence[ShipmentItemInput],
        utc_now: datetime,
    ) -> Shipment:
        sid = uuid4()
        token = sid.hex[:8].upper()
        shipment_number = f"SHP-{utc_now:%Y%m%d}-{token}"
        shipment_items = [
            ShipmentItem.create(sid, i.product_id, i.sku, i.product_name, i.quantity)
            for i in items
        ]
        return Shipment(
            shipment_id=sid,
            shipment_number=shipment_number,
            order_id=order_id,
            order_number=order_number,
            recipient_name=recipient_name,
            shipping_street=shipping_street,
            shipping_city=shipping_city,
            shipping_country=shipping_country,
            shipping_postal_code=shipping_postal_code,
            status=ShipmentStatus.PENDING,
            carrier=None,
            tracking_code=None,
            created_at_utc=utc_now,
            updated_at_utc=utc_now,
            dispatched_at_utc=None,
            delivered_at_utc=None,
            items=shipment_items,
        )

    def start_picking(self, utc_now: datetime) -> Result[None]:
        if self.status != ShipmentStatus.PENDING:
            return Result.failure(ShipmentErrors.invalid_transition(self.status, "start-picking"))
        self.status = ShipmentStatus.PICKING
        self.updated_at_utc = utc_now
        return Result.success()

    def mark_packed(self, utc_now: datetime) -> Result[None]:
        if self.status not in (ShipmentStatus.PENDING, ShipmentStatus.PICKING):
            return Result.failure(ShipmentErrors.invalid_transition(self.status, "mark-packed"))
        self.status = ShipmentStatus.PACKED
        self.updated_at_utc = utc_now
        return Result.success()

    def dispatch(self, carrier: str, tracking_code: str | None, utc_now: datetime) -> Result[None]:
        if self.status not in (ShipmentStatus.PENDING, ShipmentStatus.PICKING, ShipmentStatus.PACKED):
            return Result.failure(ShipmentErrors.invalid_transition(self.status, "dispatch"))

        clean_carrier = carrier.strip() if carrier and carrier.strip() else "DHL Express"
        resolved_tracking = (
            tracking_code.strip().upper()
            if tracking_code and tracking_code.strip()
            else f"TRK-{self.id.hex[:10].upper()}"
        )
        self.status = ShipmentStatus.DISPATCHED
        self.carrier = clean_carrier
        self.tracking_code = resolved_tracking
        self.dispatched_at_utc = utc_now
        self.updated_at_utc = utc_now
        self._raise(
            ShipmentDispatchedDomainEvent(
                shipment_id=self.id,
                shipment_number=self.shipment_number,
                order_id=self.order_id,
                carrier=clean_carrier,
                tracking_code=resolved_tracking,
            )
        )
        return Result.success()

    def confirm_delivery(self, utc_now: datetime) -> Result[None]:
        if self.status != ShipmentStatus.DISPATCHED:
            return Result.failure(ShipmentErrors.invalid_transition(self.status, "confirm-delivery"))
        self.status = ShipmentStatus.DELIVERED
        self.delivered_at_utc = utc_now
        self.updated_at_utc = utc_now
        self._raise(
            ShipmentDeliveredDomainEvent(
                shipment_id=self.id,
                shipment_number=self.shipment_number,
                order_id=self.order_id,
                delivered_at_utc=utc_now,
            )
        )
        return Result.success()

    def cancel_before_dispatch(self, utc_now: datetime) -> Result[None]:
        if self.status == ShipmentStatus.CANCELLED:
            return Result.success()
        if self.status in (ShipmentStatus.DISPATCHED, ShipmentStatus.DELIVERED):
            return Result.failure(ShipmentErrors.invalid_transition(self.status, "cancel"))
        self.status = ShipmentStatus.CANCELLED
        self.updated_at_utc = utc_now
        return Result.success()


class ShipmentRepository(Protocol):
    async def get_by_id(self, shipment_id: UUID) -> Shipment | None: ...
    async def get_by_order_id(self, order_id: UUID) -> Shipment | None: ...
    def insert(self, shipment: Shipment) -> None: ...
    def update(self, shipment: Shipment) -> None: ...


class ShipmentsUnitOfWork(Protocol):
    async def save_changes(self) -> int: ...
