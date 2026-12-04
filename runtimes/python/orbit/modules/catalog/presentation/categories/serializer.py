from __future__ import annotations

from typing import Any

from orbit.common.presentation import format_utc
from orbit.modules.catalog.application import CategoryResponse


def serialize_category(c: CategoryResponse) -> dict[str, Any]:
    return {
        "id": str(c.id),
        "slug": c.slug,
        "name": c.name,
        "description": c.description,
        "productCount": c.product_count,
        "createdAtUtc": format_utc(c.created_at_utc),
    }
