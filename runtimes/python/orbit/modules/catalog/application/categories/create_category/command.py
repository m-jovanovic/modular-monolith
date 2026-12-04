from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class CreateCategoryCommand:
    slug: str
    name: str
    description: str
