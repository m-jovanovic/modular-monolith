from __future__ import annotations

from uuid import UUID

from orbit.common.application import Clock, Validator
from orbit.common.domain import Result
from orbit.modules.catalog.application.abstractions.unit_of_work import CatalogUnitOfWork
from orbit.modules.catalog.application.abstractions.validation import SLUG_SKU_RE
from orbit.modules.catalog.application.categories.create_category.command import CreateCategoryCommand
from orbit.modules.catalog.domain import CatalogErrors, Category, CategoryRepository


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
            .matches("Slug", command.slug, SLUG_SKU_RE)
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
