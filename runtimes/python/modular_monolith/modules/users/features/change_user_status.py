from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel, ConfigDict, StrictBool

from modular_monolith.common.auth import AuthContext, InMemoryCacheService
from modular_monolith.common.domain import Result
from modular_monolith.common.kernel import Validator
from modular_monolith.common.web import no_content_response, problem_response, require_permission
from modular_monolith.modules.users.database.users_db import UsersDb
from modular_monolith.modules.users.domain import UserErrors
from modular_monolith.modules.users.features.permissions import USERS_MODIFY


@dataclass(frozen=True)
class ChangeUserStatusCommand:
    user_id: UUID
    is_active: bool | None


class ChangeUserStatusCommandHandler:
    """Deactivates a user, who can then neither sign in nor use a token they already have, or activates them again."""

    def __init__(self, cache: InMemoryCacheService, db: UsersDb) -> None:
        self._cache = cache
        self._db = db

    async def handle(self, command: ChangeUserStatusCommand) -> Result[None]:
        validator = Validator().not_empty_uuid("UserId", command.user_id)
        if command.is_active is None:
            validator.add("IsActive.NotEmpty", "'IsActive' must not be empty.")
        err = validator.build_error()
        if err is not None:
            return Result.failure(err)

        is_active = command.is_active is True
        async with self._db.transaction_scope():
            other_administrators = await self._db.lock_other_administrators(command.user_id)
            user = await self._db.get_user_for_update(command.user_id)
            if user is None:
                return Result.failure(UserErrors.not_found(command.user_id))

            if not is_active and user.is_active_administrator and not other_administrators:
                return Result.failure(UserErrors.LAST_ADMINISTRATOR)

            user.is_active = is_active
            self._db.update_status(user)
            await self._db.save_changes()

        # Evicted once the new status is committed: a request in between would otherwise cache the old one again.
        await self._cache.remove(f"auth:permissions:{user.identity_id}")
        return Result.success()


class ChangeStatusRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    isActive: StrictBool | None = None


def register_change_user_status_endpoint(
    router: APIRouter, handler: Callable[[ChangeUserStatusCommand], Awaitable[Result[None]]]
) -> None:
    @router.put("/api/users/{user_id}/status", status_code=204)
    async def change_user_status(
        user_id: UUID,
        body: ChangeStatusRequest,
        _auth: AuthContext = Depends(require_permission(USERS_MODIFY)),
    ) -> Response:
        res = await handler(ChangeUserStatusCommand(user_id=user_id, is_active=body.isActive))
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()
