from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass
from datetime import datetime
from enum import StrEnum
from typing import Protocol
from uuid import UUID, uuid4

from orbit.common.domain import DomainEvent, Entity, Error, Result


class StockMovementType(StrEnum):
    INITIAL_STOCK = "InitialStock"
    RESTOCK = "Restock"
    ADJUSTMENT = "Adjustment"
    RESERVED = "Reserved"
    RELEASED = "Released"
    DISPATCHED = "Dispatched"


class ReservationStatus(StrEnum):
    RESERVED = "Reserved"
    COMMITTED = "Committed"
    RELEASED = "Released"
    REJECTED = "Rejected"


@dataclass(frozen=True)
class ReservedLineSnapshot:
    product_id: UUID
    sku: str
    product_name: str
    quantity: int


@dataclass(frozen=True)
class LowStockDetectedDomainEvent(DomainEvent):
    product_id: UUID
    sku: str
    product_name: str
    available_quantity: int
    reorder_threshold: int


@dataclass(frozen=True)
class OrderStockReservedDomainEvent(DomainEvent):
    order_id: UUID
    order_number: str
    recipient_name: str
    shipping_street: str
    shipping_city: str
    shipping_country: str
    shipping_postal_code: str
    reserved_items: tuple[ReservedLineSnapshot, ...]


@dataclass(frozen=True)
class OrderStockRejectedDomainEvent(DomainEvent):
    order_id: UUID
    order_number: str
    reason: str


class InventoryErrors:
    INVALID_QUANTITY = Error.problem("Inventory.InvalidQuantity", "Stock quantity must be positive.")
    DISCONTINUED_PRODUCT = Error.problem(
        "Inventory.DiscontinuedProduct",
        "Cannot restock a discontinued product.",
    )
    NEGATIVE_ON_HAND = Error.problem(
        "Inventory.NegativeOnHand",
        "Stock adjustment cannot reduce available stock below zero.",
    )

    @staticmethod
    def stock_item_not_found(product_id: UUID) -> Error:
        return Error.not_found(
            "Inventory.StockItemNotFound",
            f"Stock item for product '{product_id}' was not found.",
        )

    @staticmethod
    def reservation_not_found(order_id: UUID) -> Error:
        return Error.not_found(
            "Inventory.ReservationNotFound",
            f"Stock reservation for order '{order_id}' was not found.",
        )

    @staticmethod
    def insufficient_stock(sku: str, requested: int, available: int) -> Error:
        return Error.conflict(
            "Inventory.InsufficientStock",
            f"Insufficient available stock for SKU '{sku}': requested {requested}, available {available}.",
        )


class StockMovement(Entity):
    def __init__(
        self,
        movement_id: UUID,
        stock_item_id: UUID,
        product_id: UUID,
        sku: str,
        movement_type: StockMovementType,
        quantity_delta: int,
        reference: str,
        occurred_at_utc: datetime,
    ) -> None:
        super().__init__()
        self.id = movement_id
        self.stock_item_id = stock_item_id
        self.product_id = product_id
        self.sku = sku
        self.movement_type = movement_type
        self.quantity_delta = quantity_delta
        self.reference = reference
        self.occurred_at_utc = occurred_at_utc

    @staticmethod
    def create(
        stock_item_id: UUID,
        product_id: UUID,
        sku: str,
        movement_type: StockMovementType,
        quantity_delta: int,
        reference: str,
        occurred_at_utc: datetime,
    ) -> StockMovement:
        return StockMovement(
            movement_id=uuid4(),
            stock_item_id=stock_item_id,
            product_id=product_id,
            sku=sku,
            movement_type=movement_type,
            quantity_delta=quantity_delta,
            reference=reference,
            occurred_at_utc=occurred_at_utc,
        )


class StockItem(Entity):
    def __init__(
        self,
        stock_item_id: UUID,
        product_id: UUID,
        sku: str,
        product_name: str,
        quantity_on_hand: int,
        quantity_reserved: int,
        reorder_threshold: int,
        is_discontinued: bool,
        updated_at_utc: datetime,
        row_version: str | None = None,
    ) -> None:
        super().__init__()
        self.id = stock_item_id
        self.product_id = product_id
        self.sku = sku
        self.product_name = product_name
        self.quantity_on_hand = quantity_on_hand
        self.quantity_reserved = quantity_reserved
        self.reorder_threshold = reorder_threshold
        self.is_discontinued = is_discontinued
        self.updated_at_utc = updated_at_utc
        self.row_version = row_version

    @property
    def available_quantity(self) -> int:
        return self.quantity_on_hand - self.quantity_reserved

    @staticmethod
    def provision(
        product_id: UUID,
        sku: str,
        product_name: str,
        initial_quantity: int,
        reorder_threshold: int,
        utc_now: datetime,
    ) -> tuple[StockItem, StockMovement | None]:
        safe_initial = max(0, initial_quantity)
        item = StockItem(
            stock_item_id=uuid4(),
            product_id=product_id,
            sku=sku.strip().upper(),
            product_name=product_name.strip(),
            quantity_on_hand=safe_initial,
            quantity_reserved=0,
            reorder_threshold=max(0, reorder_threshold),
            is_discontinued=False,
            updated_at_utc=utc_now,
        )
        movement = (
            StockMovement.create(
                stock_item_id=item.id,
                product_id=item.product_id,
                sku=item.sku,
                movement_type=StockMovementType.INITIAL_STOCK,
                quantity_delta=safe_initial,
                reference="Catalog publish provisioning",
                occurred_at_utc=utc_now,
            )
            if safe_initial > 0
            else None
        )
        return item, movement

    def restock(self, quantity: int, reference: str, utc_now: datetime) -> Result[StockMovement]:
        if self.is_discontinued:
            return Result.failure(InventoryErrors.DISCONTINUED_PRODUCT)
        if quantity <= 0:
            return Result.failure(InventoryErrors.INVALID_QUANTITY)

        self.quantity_on_hand += quantity
        self.updated_at_utc = utc_now
        clean_ref = reference.strip() if reference and reference.strip() else "Manual warehouse restock"
        return Result.success(
            StockMovement.create(
                stock_item_id=self.id,
                product_id=self.product_id,
                sku=self.sku,
                movement_type=StockMovementType.RESTOCK,
                quantity_delta=quantity,
                reference=clean_ref,
                occurred_at_utc=utc_now,
            )
        )

    def adjust(
        self,
        quantity_delta: int,
        new_reorder_threshold: int | None,
        reason: str,
        utc_now: datetime,
    ) -> Result[StockMovement]:
        projected = self.quantity_on_hand + quantity_delta
        if projected < self.quantity_reserved:
            return Result.failure(InventoryErrors.NEGATIVE_ON_HAND)

        self.quantity_on_hand = projected
        if new_reorder_threshold is not None:
            self.reorder_threshold = max(0, new_reorder_threshold)
        self.updated_at_utc = utc_now
        self._check_low_stock_threshold()

        clean_reason = reason.strip() if reason and reason.strip() else "Inventory cycle count adjustment"
        return Result.success(
            StockMovement.create(
                stock_item_id=self.id,
                product_id=self.product_id,
                sku=self.sku,
                movement_type=StockMovementType.ADJUSTMENT,
                quantity_delta=quantity_delta,
                reference=clean_reason,
                occurred_at_utc=utc_now,
            )
        )

    def reserve(self, quantity: int, order_number: str, utc_now: datetime) -> Result[StockMovement]:
        if quantity <= 0:
            return Result.failure(InventoryErrors.INVALID_QUANTITY)
        if self.available_quantity < quantity:
            return Result.failure(InventoryErrors.insufficient_stock(self.sku, quantity, self.available_quantity))

        self.quantity_reserved += quantity
        self.updated_at_utc = utc_now
        self._check_low_stock_threshold()
        return Result.success(
            StockMovement.create(
                stock_item_id=self.id,
                product_id=self.product_id,
                sku=self.sku,
                movement_type=StockMovementType.RESERVED,
                quantity_delta=-quantity,
                reference=f"Reserved for order {order_number}",
                occurred_at_utc=utc_now,
            )
        )

    def release_reservation(self, quantity: int, order_number: str, utc_now: datetime) -> StockMovement:
        released = min(self.quantity_reserved, max(0, quantity))
        self.quantity_reserved -= released
        self.updated_at_utc = utc_now
        return StockMovement.create(
            stock_item_id=self.id,
            product_id=self.product_id,
            sku=self.sku,
            movement_type=StockMovementType.RELEASED,
            quantity_delta=released,
            reference=f"Released from cancelled order {order_number}",
            occurred_at_utc=utc_now,
        )

    def commit_dispatch(self, quantity: int, shipment_number: str, utc_now: datetime) -> StockMovement:
        committed = min(self.quantity_reserved, max(0, quantity))
        self.quantity_reserved -= committed
        self.quantity_on_hand = max(0, self.quantity_on_hand - committed)
        self.updated_at_utc = utc_now
        return StockMovement.create(
            stock_item_id=self.id,
            product_id=self.product_id,
            sku=self.sku,
            movement_type=StockMovementType.DISPATCHED,
            quantity_delta=-committed,
            reference=f"Dispatched in shipment {shipment_number}",
            occurred_at_utc=utc_now,
        )

    def mark_discontinued(self, utc_now: datetime) -> None:
        self.is_discontinued = True
        self.updated_at_utc = utc_now

    def _check_low_stock_threshold(self) -> None:
        if self.available_quantity <= self.reorder_threshold and not self.is_discontinued:
            self._raise(
                LowStockDetectedDomainEvent(
                    product_id=self.product_id,
                    sku=self.sku,
                    product_name=self.product_name,
                    available_quantity=self.available_quantity,
                    reorder_threshold=self.reorder_threshold,
                )
            )


@dataclass(frozen=True)
class StockReservationLine:
    id: UUID
    stock_reservation_id: UUID
    product_id: UUID
    sku: str
    product_name: str
    quantity: int

    @staticmethod
    def create(
        reservation_id: UUID,
        product_id: UUID,
        sku: str,
        product_name: str,
        quantity: int,
    ) -> StockReservationLine:
        return StockReservationLine(
            id=uuid4(),
            stock_reservation_id=reservation_id,
            product_id=product_id,
            sku=sku,
            product_name=product_name,
            quantity=quantity,
        )


class StockReservation(Entity):
    def __init__(
        self,
        reservation_id: UUID,
        order_id: UUID,
        order_number: str,
        recipient_name: str,
        shipping_street: str,
        shipping_city: str,
        shipping_country: str,
        shipping_postal_code: str,
        status: ReservationStatus,
        rejection_reason: str | None,
        created_at_utc: datetime,
        updated_at_utc: datetime,
        lines: list[StockReservationLine],
    ) -> None:
        super().__init__()
        self.id = reservation_id
        self.order_id = order_id
        self.order_number = order_number
        self.recipient_name = recipient_name
        self.shipping_street = shipping_street
        self.shipping_city = shipping_city
        self.shipping_country = shipping_country
        self.shipping_postal_code = shipping_postal_code
        self.status = status
        self.rejection_reason = rejection_reason
        self.created_at_utc = created_at_utc
        self.updated_at_utc = updated_at_utc
        self._lines = list(lines)

    @property
    def lines(self) -> tuple[StockReservationLine, ...]:
        return tuple(self._lines)

    @staticmethod
    def create_reserved(
        order_id: UUID,
        order_number: str,
        recipient_name: str,
        shipping_street: str,
        shipping_city: str,
        shipping_country: str,
        shipping_postal_code: str,
        items: Sequence[ReservedLineSnapshot],
        utc_now: datetime,
    ) -> StockReservation:
        res_id = uuid4()
        lines = [
            StockReservationLine.create(res_id, i.product_id, i.sku, i.product_name, i.quantity)
            for i in items
        ]
        reservation = StockReservation(
            reservation_id=res_id,
            order_id=order_id,
            order_number=order_number,
            recipient_name=recipient_name,
            shipping_street=shipping_street,
            shipping_city=shipping_city,
            shipping_country=shipping_country,
            shipping_postal_code=shipping_postal_code,
            status=ReservationStatus.RESERVED,
            rejection_reason=None,
            created_at_utc=utc_now,
            updated_at_utc=utc_now,
            lines=lines,
        )
        reservation._raise(
            OrderStockReservedDomainEvent(
                order_id=order_id,
                order_number=order_number,
                recipient_name=recipient_name,
                shipping_street=shipping_street,
                shipping_city=shipping_city,
                shipping_country=shipping_country,
                shipping_postal_code=shipping_postal_code,
                reserved_items=tuple(items),
            )
        )
        return reservation

    @staticmethod
    def create_rejected(
        order_id: UUID,
        order_number: str,
        recipient_name: str,
        reason: str,
        utc_now: datetime,
    ) -> StockReservation:
        reservation = StockReservation(
            reservation_id=uuid4(),
            order_id=order_id,
            order_number=order_number,
            recipient_name=recipient_name,
            shipping_street="",
            shipping_city="",
            shipping_country="",
            shipping_postal_code="",
            status=ReservationStatus.REJECTED,
            rejection_reason=reason,
            created_at_utc=utc_now,
            updated_at_utc=utc_now,
            lines=[],
        )
        reservation._raise(OrderStockRejectedDomainEvent(order_id=order_id, order_number=order_number, reason=reason))
        return reservation

    def mark_released(self, utc_now: datetime) -> bool:
        if self.status != ReservationStatus.RESERVED:
            return False
        self.status = ReservationStatus.RELEASED
        self.updated_at_utc = utc_now
        return True

    def mark_committed(self, utc_now: datetime) -> bool:
        if self.status != ReservationStatus.RESERVED:
            return False
        self.status = ReservationStatus.COMMITTED
        self.updated_at_utc = utc_now
        return True


class StockRepository(Protocol):
    async def get_by_product_id(self, product_id: UUID) -> StockItem | None: ...
    async def get_by_product_ids_for_update(self, product_ids: Sequence[UUID]) -> dict[UUID, StockItem]: ...
    async def get_reservation_by_order_id(self, order_id: UUID) -> StockReservation | None: ...
    def insert_stock_item(self, item: StockItem) -> None: ...
    def update_stock_item(self, item: StockItem) -> None: ...
    def insert_movement(self, movement: StockMovement) -> None: ...
    def insert_reservation(self, reservation: StockReservation) -> None: ...
    def update_reservation(self, reservation: StockReservation) -> None: ...


class InventoryUnitOfWork(Protocol):
    async def save_changes(self) -> int: ...
