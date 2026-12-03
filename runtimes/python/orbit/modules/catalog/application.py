from __future__ import annotations

import re
from collections.abc import Awaitable, Callable, Sequence
from dataclasses import dataclass
from datetime import datetime
from decimal import Decimal
from uuid import UUID

from orbit.common.application import (
    Clock,
    DbQueryExecutor,
    EventBus,
    PagedList,
    Validator,
)
from orbit.common.domain import Result
from orbit.modules.catalog.domain import (
    CatalogErrors,
    CatalogUnitOfWork,
    Category,
    CategoryRepository,
    Product,
    ProductDiscontinuedDomainEvent,
    ProductPriceUpdatedDomainEvent,
    ProductPublishedDomainEvent,
    ProductRepository,
)
from orbit.modules.catalog.integration_events import (
    ProductDiscontinuedIntegrationEvent,
    ProductPriceUpdatedIntegrationEvent,
    ProductPublishedIntegrationEvent,
)
from orbit.modules.catalog.public_api import ProductSnapshot

_SLUG_SKU_RE = re.compile(r"^[a-zA-Z0-9-]+$")


@dataclass(frozen=True)
class CategoryResponse:
    id: UUID
    slug: str
    name: str
    description: str
    product_count: int
    created_at_utc: datetime


@dataclass(frozen=True)
class ProductResponse:
    id: UUID
    category_id: UUID
    category_name: str
    sku: str
    name: str
    description: str
    unit_price: Decimal
    currency: str
    weight_grams: int
    initial_stock_quantity: int
    reorder_threshold: int
    status: str
    created_at_utc: datetime
    updated_at_utc: datetime


@dataclass(frozen=True)
class CreateCategoryCommand:
    slug: str
    name: str
    description: str


@dataclass(frozen=True)
class CreateProductCommand:
    category_id: UUID
    sku: str
    name: str
    description: str
    unit_price: Decimal
    currency: str
    weight_grams: int
    initial_stock_quantity: int
    reorder_threshold: int
    publish_immediately: bool


@dataclass(frozen=True)
class PublishProductCommand:
    product_id: UUID


@dataclass(frozen=True)
class UpdateProductDetailsCommand:
    product_id: UUID
    name: str
    description: str
    weight_grams: int


@dataclass(frozen=True)
class UpdateProductPriceCommand:
    product_id: UUID
    unit_price: Decimal


@dataclass(frozen=True)
class DiscontinueProductCommand:
    product_id: UUID


@dataclass(frozen=True)
class SearchProductsQuery:
    search_term: str | None = None
    category_id: UUID | None = None
    status: str | None = None
    page: int = 1
    page_size: int = 25


class CreateCategoryCommandHandler:
    def __init__(self, repo: CategoryRepository, clock: Clock, uow: CatalogUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: CreateCategoryCommand) -> Result[UUID]:
        err = (
            Validator()
            .not_empty("Slug", command.slug)
            .max_length("Slug", command.slug, 80)
            .matches("Slug", command.slug, _SLUG_SKU_RE)
            .not_empty("Name", command.name)
            .max_length("Name", command.name, 120)
            .max_length("Description", command.description, 500)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        slug = command.slug.strip().lower()
        if await self._repo.exists_by_slug(slug):
            return Result.failure(CatalogErrors.CATEGORY_SLUG_EXISTS)

        created = Category.create(slug, command.name, command.description, self._clock.now_utc())
        if created.is_failure:
            return Result.failure(created.error)

        self._repo.insert(created.value)
        await self._uow.save_changes()
        return Result.success(created.value.id)


class CreateProductCommandHandler:
    def __init__(
        self,
        cat_repo: CategoryRepository,
        prod_repo: ProductRepository,
        clock: Clock,
        uow: CatalogUnitOfWork,
    ) -> None:
        self._cat_repo = cat_repo
        self._prod_repo = prod_repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: CreateProductCommand) -> Result[UUID]:
        err = (
            Validator()
            .not_empty_uuid("CategoryId", command.category_id)
            .not_empty("Sku", command.sku)
            .max_length("Sku", command.sku, 40)
            .matches("Sku", command.sku, _SLUG_SKU_RE)
            .not_empty("Name", command.name)
            .max_length("Name", command.name, 200)
            .max_length("Description", command.description, 2000)
            .greater_than("UnitPrice", command.unit_price, Decimal("0"))
            .not_empty("Currency", command.currency)
            .exact_length("Currency", command.currency, 3)
            .greater_than("WeightGrams", command.weight_grams, 0)
            .greater_than_or_equal("InitialStockQuantity", command.initial_stock_quantity, 0)
            .greater_than_or_equal("ReorderThreshold", command.reorder_threshold, 0)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        category = await self._cat_repo.get_by_id(command.category_id)
        if category is None:
            return Result.failure(CatalogErrors.category_not_found(command.category_id))

        normalized_sku = command.sku.strip().upper()
        if await self._prod_repo.exists_by_sku(normalized_sku):
            return Result.failure(CatalogErrors.duplicate_sku(normalized_sku))

        now = self._clock.now_utc()
        draft_res = Product.create_draft(
            category_id=command.category_id,
            sku=normalized_sku,
            name=command.name,
            description=command.description,
            unit_price=command.unit_price,
            currency=command.currency,
            weight_grams=command.weight_grams,
            initial_stock_quantity=command.initial_stock_quantity,
            reorder_threshold=command.reorder_threshold,
            created_at_utc=now,
        )
        if draft_res.is_failure:
            return Result.failure(draft_res.error)

        product = draft_res.value
        if command.publish_immediately:
            pub_res = product.publish(now)
            if pub_res.is_failure:
                return Result.failure(pub_res.error)

        self._prod_repo.insert(product)
        await self._uow.save_changes()
        return Result.success(product.id)


class PublishProductCommandHandler:
    def __init__(self, repo: ProductRepository, clock: Clock, uow: CatalogUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: PublishProductCommand) -> Result[None]:
        err = Validator().not_empty_uuid("ProductId", command.product_id).build_error()
        if err is not None:
            return Result.failure(err)

        product = await self._repo.get_by_id(command.product_id)
        if product is None:
            return Result.failure(CatalogErrors.product_not_found(command.product_id))

        res = product.publish(self._clock.now_utc())
        if res.is_failure:
            return res

        self._repo.update(product)
        await self._uow.save_changes()
        return Result.success()


class UpdateProductDetailsCommandHandler:
    def __init__(self, repo: ProductRepository, clock: Clock, uow: CatalogUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: UpdateProductDetailsCommand) -> Result[None]:
        err = (
            Validator()
            .not_empty_uuid("ProductId", command.product_id)
            .not_empty("Name", command.name)
            .max_length("Name", command.name, 200)
            .max_length("Description", command.description, 2000)
            .greater_than("WeightGrams", command.weight_grams, 0)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        product = await self._repo.get_by_id(command.product_id)
        if product is None:
            return Result.failure(CatalogErrors.product_not_found(command.product_id))

        res = product.update_details(command.name, command.description, command.weight_grams, self._clock.now_utc())
        if res.is_failure:
            return res

        self._repo.update(product)
        await self._uow.save_changes()
        return Result.success()


class UpdateProductPriceCommandHandler:
    def __init__(self, repo: ProductRepository, clock: Clock, uow: CatalogUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: UpdateProductPriceCommand) -> Result[None]:
        err = (
            Validator()
            .not_empty_uuid("ProductId", command.product_id)
            .greater_than("UnitPrice", command.unit_price, Decimal("0"))
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        product = await self._repo.get_by_id(command.product_id)
        if product is None:
            return Result.failure(CatalogErrors.product_not_found(command.product_id))

        res = product.update_price(command.unit_price, self._clock.now_utc())
        if res.is_failure:
            return res

        self._repo.update(product)
        await self._uow.save_changes()
        return Result.success()


class DiscontinueProductCommandHandler:
    def __init__(self, repo: ProductRepository, clock: Clock, uow: CatalogUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: DiscontinueProductCommand) -> Result[None]:
        err = Validator().not_empty_uuid("ProductId", command.product_id).build_error()
        if err is not None:
            return Result.failure(err)

        product = await self._repo.get_by_id(command.product_id)
        if product is None:
            return Result.failure(CatalogErrors.product_not_found(command.product_id))

        res = product.discontinue(self._clock.now_utc())
        if res.is_failure:
            return res

        self._repo.update(product)
        await self._uow.save_changes()
        return Result.success()


class GetCategoriesQueryHandler:
    _SQL = """
        SELECT
            c.id,
            c.slug,
            c.name,
            c.description,
            COUNT(p.id)::int AS product_count,
            c.created_at_utc
        FROM catalog.categories c
        LEFT JOIN catalog.products p ON p.category_id = c.id
        GROUP BY c.id, c.slug, c.name, c.description, c.created_at_utc
        ORDER BY c.name ASC
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self) -> Result[list[CategoryResponse]]:
        rows = await self._db.fetch_all(self._SQL)
        return Result.success(
            [
                CategoryResponse(
                    id=r["id"],
                    slug=r["slug"],
                    name=r["name"],
                    description=r["description"],
                    product_count=int(r["product_count"]),
                    created_at_utc=r["created_at_utc"],
                )
                for r in rows
            ]
        )


def _map_product_row(r: dict[str, object]) -> ProductResponse:
    return ProductResponse(
        id=r["id"],  # type: ignore[arg-type]
        category_id=r["category_id"],  # type: ignore[arg-type]
        category_name=str(r["category_name"]),
        sku=str(r["sku"]),
        name=str(r["name"]),
        description=str(r["description"]),
        unit_price=Decimal(str(r["unit_price"])),
        currency=str(r["currency"]),
        weight_grams=int(r["weight_grams"]),  # type: ignore[arg-type]
        initial_stock_quantity=int(r["initial_stock_quantity"]),  # type: ignore[arg-type]
        reorder_threshold=int(r["reorder_threshold"]),  # type: ignore[arg-type]
        status=str(r["status"]),
        created_at_utc=r["created_at_utc"],  # type: ignore[arg-type]
        updated_at_utc=r["updated_at_utc"],  # type: ignore[arg-type]
    )


class GetProductByIdQueryHandler:
    _SQL = """
        SELECT
            p.id,
            p.category_id,
            c.name AS category_name,
            p.sku,
            p.name,
            p.description,
            p.unit_price,
            p.currency,
            p.weight_grams,
            p.initial_stock_quantity,
            p.reorder_threshold,
            p.status,
            p.created_at_utc,
            p.updated_at_utc
        FROM catalog.products p
        JOIN catalog.categories c ON c.id = p.category_id
        WHERE p.id = %s
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, product_id: UUID) -> Result[ProductResponse]:
        row = await self._db.fetch_one(self._SQL, (product_id,))
        if row is None:
            return Result.failure(CatalogErrors.product_not_found(product_id))
        return Result.success(_map_product_row(row))


class SearchProductsQueryHandler:
    _COUNT_SQL = """
        SELECT COUNT(*)::int AS cnt
        FROM catalog.products p
        WHERE (%s::uuid IS NULL OR p.category_id = %s::uuid)
          AND (%s::text IS NULL OR p.status = %s::text)
          AND (%s::text IS NULL OR p.name ILIKE %s::text OR p.sku ILIKE %s::text)
    """
    _ITEMS_SQL = """
        SELECT
            p.id,
            p.category_id,
            c.name AS category_name,
            p.sku,
            p.name,
            p.description,
            p.unit_price,
            p.currency,
            p.weight_grams,
            p.initial_stock_quantity,
            p.reorder_threshold,
            p.status,
            p.created_at_utc,
            p.updated_at_utc
        FROM catalog.products p
        JOIN catalog.categories c ON c.id = p.category_id
        WHERE (%s::uuid IS NULL OR p.category_id = %s::uuid)
          AND (%s::text IS NULL OR p.status = %s::text)
          AND (%s::text IS NULL OR p.name ILIKE %s::text OR p.sku ILIKE %s::text)
        ORDER BY p.created_at_utc DESC
        LIMIT %s OFFSET %s
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, query: SearchProductsQuery) -> Result[PagedList[ProductResponse]]:
        page = max(1, query.page)
        page_size = min(100, max(1, query.page_size))
        offset = (page - 1) * page_size

        status = query.status.strip() if query.status and query.status.strip() else None
        pattern = f"%{query.search_term.strip()}%" if query.search_term and query.search_term.strip() else None
        filter_params = (
            query.category_id,
            query.category_id,
            status,
            status,
            pattern,
            pattern,
            pattern,
        )
        total = int(await self._db.fetch_val(self._COUNT_SQL, filter_params) or 0)
        rows = await self._db.fetch_all(self._ITEMS_SQL, (*filter_params, page_size, offset))
        items = [_map_product_row(r) for r in rows]
        return Result.success(PagedList(items=items, page=page, page_size=page_size, total_count=total))


class CatalogPublicApiService:
    _SQL = """
        SELECT id, sku, name, unit_price, currency, weight_grams
        FROM catalog.products
        WHERE id = ANY(%s) AND status = 'Active'
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def get_active_products_by_ids(self, product_ids: Sequence[UUID]) -> dict[UUID, ProductSnapshot]:
        if not product_ids:
            return {}
        rows = await self._db.fetch_all(self._SQL, (list(product_ids),))
        return {
            r["id"]: ProductSnapshot(
                product_id=r["id"],
                sku=str(r["sku"]),
                name=str(r["name"]),
                unit_price=Decimal(str(r["unit_price"])),
                currency=str(r["currency"]),
                weight_grams=int(r["weight_grams"]),
            )
            for r in rows
        }


class ProductPublishedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: ProductPublishedDomainEvent) -> None:
        await self._event_bus.publish(
            ProductPublishedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                product_id=ev.product_id,
                sku=ev.sku,
                name=ev.name,
                unit_price=ev.unit_price,
                currency=ev.currency,
                initial_stock_quantity=ev.initial_stock_quantity,
                reorder_threshold=ev.reorder_threshold,
            )
        )


class ProductPriceUpdatedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: ProductPriceUpdatedDomainEvent) -> None:
        await self._event_bus.publish(
            ProductPriceUpdatedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                product_id=ev.product_id,
                sku=ev.sku,
                previous_unit_price=ev.previous_unit_price,
                new_unit_price=ev.new_unit_price,
                currency=ev.currency,
            )
        )


class ProductDiscontinuedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: ProductDiscontinuedDomainEvent) -> None:
        await self._event_bus.publish(
            ProductDiscontinuedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                product_id=ev.product_id,
                sku=ev.sku,
            )
        )


@dataclass(frozen=True)
class CatalogApplication:
    create_category: Callable[[CreateCategoryCommand], Awaitable[Result[UUID]]]
    get_categories: Callable[[], Awaitable[Result[list[CategoryResponse]]]]
    create_product: Callable[[CreateProductCommand], Awaitable[Result[UUID]]]
    publish_product: Callable[[PublishProductCommand], Awaitable[Result[None]]]
    update_product_details: Callable[[UpdateProductDetailsCommand], Awaitable[Result[None]]]
    update_product_price: Callable[[UpdateProductPriceCommand], Awaitable[Result[None]]]
    discontinue_product: Callable[[DiscontinueProductCommand], Awaitable[Result[None]]]
    get_product_by_id: Callable[[UUID], Awaitable[Result[ProductResponse]]]
    search_products: Callable[[SearchProductsQuery], Awaitable[Result[PagedList[ProductResponse]]]]
