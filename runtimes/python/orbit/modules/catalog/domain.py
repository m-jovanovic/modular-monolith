from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from decimal import Decimal
from enum import StrEnum
from typing import Protocol
from uuid import UUID, uuid4

from orbit.common.domain import DomainEvent, Entity, Error, Result


def _round_money(val: Decimal) -> Decimal:
    return val.quantize(Decimal("0.01"))


class ProductStatus(StrEnum):
    DRAFT = "Draft"
    ACTIVE = "Active"
    DISCONTINUED = "Discontinued"


@dataclass(frozen=True)
class ProductPublishedDomainEvent(DomainEvent):
    product_id: UUID
    sku: str
    name: str
    unit_price: Decimal
    currency: str
    initial_stock_quantity: int
    reorder_threshold: int


@dataclass(frozen=True)
class ProductPriceUpdatedDomainEvent(DomainEvent):
    product_id: UUID
    sku: str
    previous_unit_price: Decimal
    new_unit_price: Decimal
    currency: str


@dataclass(frozen=True)
class ProductDiscontinuedDomainEvent(DomainEvent):
    product_id: UUID
    sku: str


class CatalogErrors:
    CATEGORY_SLUG_EXISTS = Error.conflict(
        "Catalog.CategorySlugExists",
        "A category with the same slug already exists.",
    )
    NON_POSITIVE_PRICE = Error.problem(
        "Catalog.NonPositivePrice",
        "Unit price must be greater than zero.",
    )
    CANNOT_PUBLISH_DISCONTINUED = Error.problem(
        "Catalog.CannotPublishDiscontinued",
        "A discontinued product cannot be republished.",
    )
    ALREADY_PUBLISHED = Error.conflict(
        "Catalog.AlreadyPublished",
        "Product is already active in the catalog.",
    )
    PRODUCT_DISCONTINUED = Error.problem(
        "Catalog.ProductDiscontinued",
        "Discontinued products cannot be modified.",
    )
    NOT_ACTIVE = Error.problem(
        "Catalog.NotActive",
        "Only active or draft products can be discontinued.",
    )

    @staticmethod
    def category_not_found(category_id: UUID) -> Error:
        return Error.not_found("Catalog.CategoryNotFound", f"Category '{category_id}' was not found.")

    @staticmethod
    def product_not_found(product_id: UUID) -> Error:
        return Error.not_found("Catalog.ProductNotFound", f"Product '{product_id}' was not found.")

    @staticmethod
    def duplicate_sku(sku: str) -> Error:
        return Error.conflict("Catalog.DuplicateSku", f"A product with SKU '{sku}' already exists.")


class Category(Entity):
    def __init__(
        self,
        category_id: UUID,
        slug: str,
        name: str,
        description: str,
        created_at_utc: datetime,
    ) -> None:
        super().__init__()
        self.id = category_id
        self.slug = slug
        self.name = name
        self.description = description
        self.created_at_utc = created_at_utc

    @staticmethod
    def create(slug: str, name: str, description: str, created_at_utc: datetime) -> Result[Category]:
        if not slug or not slug.strip() or not name or not name.strip():
            return Result.failure(Error.problem("Catalog.InvalidCategory", "Category slug and name are required."))
        return Result.success(
            Category(
                category_id=uuid4(),
                slug=slug.strip().lower(),
                name=name.strip(),
                description=description.strip(),
                created_at_utc=created_at_utc,
            )
        )


class Product(Entity):
    def __init__(
        self,
        product_id: UUID,
        category_id: UUID,
        sku: str,
        name: str,
        description: str,
        unit_price: Decimal,
        currency: str,
        weight_grams: int,
        initial_stock_quantity: int,
        reorder_threshold: int,
        status: ProductStatus,
        created_at_utc: datetime,
        updated_at_utc: datetime,
    ) -> None:
        super().__init__()
        self.id = product_id
        self.category_id = category_id
        self.sku = sku
        self.name = name
        self.description = description
        self.unit_price = unit_price
        self.currency = currency
        self.weight_grams = weight_grams
        self.initial_stock_quantity = initial_stock_quantity
        self.reorder_threshold = reorder_threshold
        self.status = status
        self.created_at_utc = created_at_utc
        self.updated_at_utc = updated_at_utc

    @staticmethod
    def create_draft(
        category_id: UUID,
        sku: str,
        name: str,
        description: str,
        unit_price: Decimal,
        currency: str,
        weight_grams: int,
        initial_stock_quantity: int,
        reorder_threshold: int,
        created_at_utc: datetime,
    ) -> Result[Product]:
        if unit_price <= Decimal("0"):
            return Result.failure(CatalogErrors.NON_POSITIVE_PRICE)
        clean_currency = currency.strip().upper() if currency and currency.strip() else "USD"
        return Result.success(
            Product(
                product_id=uuid4(),
                category_id=category_id,
                sku=sku.strip().upper(),
                name=name.strip(),
                description=description.strip(),
                unit_price=_round_money(unit_price),
                currency=clean_currency,
                weight_grams=max(1, weight_grams),
                initial_stock_quantity=max(0, initial_stock_quantity),
                reorder_threshold=max(0, reorder_threshold),
                status=ProductStatus.DRAFT,
                created_at_utc=created_at_utc,
                updated_at_utc=created_at_utc,
            )
        )

    def publish(self, utc_now: datetime) -> Result[None]:
        if self.status == ProductStatus.DISCONTINUED:
            return Result.failure(CatalogErrors.CANNOT_PUBLISH_DISCONTINUED)
        if self.status == ProductStatus.ACTIVE:
            return Result.failure(CatalogErrors.ALREADY_PUBLISHED)
        if self.unit_price <= Decimal("0"):
            return Result.failure(CatalogErrors.NON_POSITIVE_PRICE)

        self.status = ProductStatus.ACTIVE
        self.updated_at_utc = utc_now
        self._raise(
            ProductPublishedDomainEvent(
                product_id=self.id,
                sku=self.sku,
                name=self.name,
                unit_price=self.unit_price,
                currency=self.currency,
                initial_stock_quantity=self.initial_stock_quantity,
                reorder_threshold=self.reorder_threshold,
            )
        )
        return Result.success()

    def update_details(self, name: str, description: str, weight_grams: int, utc_now: datetime) -> Result[None]:
        if self.status == ProductStatus.DISCONTINUED:
            return Result.failure(CatalogErrors.PRODUCT_DISCONTINUED)
        self.name = name.strip()
        self.description = description.strip()
        self.weight_grams = max(1, weight_grams)
        self.updated_at_utc = utc_now
        return Result.success()

    def update_price(self, new_unit_price: Decimal, utc_now: datetime) -> Result[None]:
        if self.status == ProductStatus.DISCONTINUED:
            return Result.failure(CatalogErrors.PRODUCT_DISCONTINUED)
        if new_unit_price <= Decimal("0"):
            return Result.failure(CatalogErrors.NON_POSITIVE_PRICE)

        rounded = _round_money(new_unit_price)
        if self.unit_price == rounded:
            return Result.success()

        previous = self.unit_price
        self.unit_price = rounded
        self.updated_at_utc = utc_now
        if self.status == ProductStatus.ACTIVE:
            self._raise(
                ProductPriceUpdatedDomainEvent(
                    product_id=self.id,
                    sku=self.sku,
                    previous_unit_price=previous,
                    new_unit_price=self.unit_price,
                    currency=self.currency,
                )
            )
        return Result.success()

    def discontinue(self, utc_now: datetime) -> Result[None]:
        if self.status == ProductStatus.DISCONTINUED:
            return Result.failure(CatalogErrors.NOT_ACTIVE)
        was_active = self.status == ProductStatus.ACTIVE
        self.status = ProductStatus.DISCONTINUED
        self.updated_at_utc = utc_now
        if was_active:
            self._raise(ProductDiscontinuedDomainEvent(product_id=self.id, sku=self.sku))
        return Result.success()


class CategoryRepository(Protocol):
    async def get_by_id(self, category_id: UUID) -> Category | None: ...
    async def exists_by_slug(self, slug: str) -> bool: ...
    def insert(self, category: Category) -> None: ...


class ProductRepository(Protocol):
    async def get_by_id(self, product_id: UUID) -> Product | None: ...
    async def exists_by_sku(self, sku: str) -> bool: ...
    def insert(self, product: Product) -> None: ...
    def update(self, product: Product) -> None: ...


class CatalogUnitOfWork(Protocol):
    async def save_changes(self) -> int: ...
