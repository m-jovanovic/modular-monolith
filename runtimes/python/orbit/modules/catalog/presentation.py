from __future__ import annotations

from decimal import Decimal
from typing import Any
from uuid import UUID

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict

from orbit.common.application import AuthContext
from orbit.common.presentation import (
    format_utc,
    no_content_response,
    problem_response,
    require_permission,
    to_money,
)
from orbit.modules.catalog.application import (
    CatalogApplication,
    CategoryResponse,
    CreateCategoryCommand,
    CreateProductCommand,
    DiscontinueProductCommand,
    ProductResponse,
    PublishProductCommand,
    SearchProductsQuery,
    UpdateProductDetailsCommand,
    UpdateProductPriceCommand,
)


class CreateCategoryRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    slug: str = ""
    name: str = ""
    description: str | None = ""


class CreateProductRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    categoryId: UUID
    sku: str = ""
    name: str = ""
    description: str | None = ""
    unitPrice: Decimal = Decimal("0")
    currency: str | None = "USD"
    weightGrams: int = 0
    initialStockQuantity: int = 0
    reorderThreshold: int = 5
    publishImmediately: bool = True


class UpdateProductDetailsRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    name: str = ""
    description: str | None = ""
    weightGrams: int = 0


class UpdateProductPriceRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    unitPrice: Decimal = Decimal("0")


def _serialize_category(c: CategoryResponse) -> dict[str, Any]:
    return {
        "id": str(c.id),
        "slug": c.slug,
        "name": c.name,
        "description": c.description,
        "productCount": c.product_count,
        "createdAtUtc": format_utc(c.created_at_utc),
    }


def _serialize_product(p: ProductResponse) -> dict[str, Any]:
    return {
        "id": str(p.id),
        "categoryId": str(p.category_id),
        "categoryName": p.category_name,
        "sku": p.sku,
        "name": p.name,
        "description": p.description,
        "unitPrice": to_money(p.unit_price),
        "currency": p.currency,
        "weightGrams": p.weight_grams,
        "initialStockQuantity": p.initial_stock_quantity,
        "reorderThreshold": p.reorder_threshold,
        "status": p.status,
        "createdAtUtc": format_utc(p.created_at_utc),
        "updatedAtUtc": format_utc(p.updated_at_utc),
    }


def create_catalog_router(app_service: CatalogApplication) -> APIRouter:
    router = APIRouter(tags=["Catalog"])

    @router.get("/api/catalog/categories")
    async def get_categories() -> Response:
        res = await app_service.get_categories()
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=[_serialize_category(c) for c in res.value])

    @router.post("/api/catalog/categories", status_code=201)
    async def create_category(
        body: CreateCategoryRequest,
        _auth: AuthContext = Depends(require_permission("catalog:modify")),
    ) -> Response:
        res = await app_service.create_category(
            CreateCategoryCommand(
                slug=body.slug,
                name=body.name,
                description=body.description or "",
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(
            status_code=201,
            content={"categoryId": str(res.value)},
            headers={"Location": f"/api/catalog/categories/{res.value}"},
        )

    @router.get("/api/catalog/products")
    async def search_products(
        search: str | None = None,
        categoryId: UUID | None = None,
        status: str | None = None,
        page: int = 1,
        pageSize: int = 25,
    ) -> Response:
        res = await app_service.search_products(
            SearchProductsQuery(
                search_term=search,
                category_id=categoryId,
                status=status,
                page=page,
                page_size=pageSize,
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        paged = res.value
        return JSONResponse(
            status_code=200,
            content={
                "items": [_serialize_product(p) for p in paged.items],
                "page": paged.page,
                "pageSize": paged.page_size,
                "totalCount": paged.total_count,
                "hasNextPage": paged.has_next_page,
                "hasPreviousPage": paged.has_previous_page,
            },
        )

    @router.get("/api/catalog/products/{product_id}")
    async def get_product_by_id(product_id: UUID) -> Response:
        res = await app_service.get_product_by_id(product_id)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=_serialize_product(res.value))

    @router.post("/api/catalog/products", status_code=201)
    async def create_product(
        body: CreateProductRequest,
        _auth: AuthContext = Depends(require_permission("catalog:modify")),
    ) -> Response:
        res = await app_service.create_product(
            CreateProductCommand(
                category_id=body.categoryId,
                sku=body.sku,
                name=body.name,
                description=body.description or "",
                unit_price=body.unitPrice,
                currency=body.currency or "USD",
                weight_grams=body.weightGrams,
                initial_stock_quantity=body.initialStockQuantity,
                reorder_threshold=body.reorderThreshold,
                publish_immediately=body.publishImmediately,
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(
            status_code=201,
            content={"productId": str(res.value)},
            headers={"Location": f"/api/catalog/products/{res.value}"},
        )

    @router.post("/api/catalog/products/{product_id}/publish", status_code=204)
    async def publish_product(
        product_id: UUID,
        _auth: AuthContext = Depends(require_permission("catalog:modify")),
    ) -> Response:
        res = await app_service.publish_product(PublishProductCommand(product_id=product_id))
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()

    @router.put("/api/catalog/products/{product_id}", status_code=204)
    async def update_product_details(
        product_id: UUID,
        body: UpdateProductDetailsRequest,
        _auth: AuthContext = Depends(require_permission("catalog:modify")),
    ) -> Response:
        res = await app_service.update_product_details(
            UpdateProductDetailsCommand(
                product_id=product_id,
                name=body.name,
                description=body.description or "",
                weight_grams=body.weightGrams,
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()

    @router.put("/api/catalog/products/{product_id}/price", status_code=204)
    async def update_product_price(
        product_id: UUID,
        body: UpdateProductPriceRequest,
        _auth: AuthContext = Depends(require_permission("catalog:modify")),
    ) -> Response:
        res = await app_service.update_product_price(
            UpdateProductPriceCommand(product_id=product_id, unit_price=body.unitPrice)
        )
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()

    @router.post("/api/catalog/products/{product_id}/discontinue", status_code=204)
    async def discontinue_product(
        product_id: UUID,
        _auth: AuthContext = Depends(require_permission("catalog:modify")),
    ) -> Response:
        res = await app_service.discontinue_product(DiscontinueProductCommand(product_id=product_id))
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()

    return router
