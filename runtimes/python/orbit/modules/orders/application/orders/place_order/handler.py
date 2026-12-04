from __future__ import annotations

from uuid import UUID

from orbit.common.application import Clock, Validator
from orbit.common.domain import Result
from orbit.modules.catalog.public_api import CatalogPublicApi
from orbit.modules.orders.application.abstractions.unit_of_work import OrdersUnitOfWork
from orbit.modules.orders.application.orders.place_order.command import PlaceOrderCommand
from orbit.modules.orders.domain import (
    Customer,
    CustomerRepository,
    Order,
    OrderErrors,
    OrderLineSnapshot,
    OrderRepository,
)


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
            .max_length("RecipientName", (command.recipient_name or "").strip(), 200)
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
