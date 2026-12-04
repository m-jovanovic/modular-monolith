from __future__ import annotations

from orbit.modules.catalog.application.products.discontinue_product.command import DiscontinueProductCommand
from orbit.modules.catalog.application.products.discontinue_product.event_handler import (
    ProductDiscontinuedDomainEventHandler,
)
from orbit.modules.catalog.application.products.discontinue_product.handler import (
    DiscontinueProductCommandHandler,
)

__all__ = [
    "DiscontinueProductCommand",
    "DiscontinueProductCommandHandler",
    "ProductDiscontinuedDomainEventHandler",
]
