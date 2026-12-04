from __future__ import annotations

from orbit.common.application import CacheService, Validator
from orbit.common.domain import Result
from orbit.modules.users.application.abstractions.unit_of_work import UsersUnitOfWork
from orbit.modules.users.application.users.change_user_role.command import ChangeUserRoleCommand
from orbit.modules.users.domain import Role, UserErrors, UserRepository


class ChangeUserRoleCommandHandler:
    def __init__(self, repo: UserRepository, cache: CacheService, uow: UsersUnitOfWork) -> None:
        self._repo = repo
        self._cache = cache
        self._uow = uow

    async def handle(self, command: ChangeUserRoleCommand) -> Result[None]:
        err = (
            Validator()
            .not_empty_uuid("UserId", command.user_id)
            .not_empty("RoleName", command.role_name)
            .max_length("RoleName", command.role_name, 50)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        role = Role.from_name(command.role_name.strip())
        if role is None:
            return Result.failure(UserErrors.invalid_role(command.role_name))

        user = await self._repo.get_by_id(command.user_id)
        if user is None:
            return Result.failure(UserErrors.not_found(command.user_id))

        user.set_single_role(role)
        self._repo.update(user)
        await self._uow.save_changes()
        await self._cache.remove(f"auth:permissions:{user.identity_id}")
        return Result.success()
