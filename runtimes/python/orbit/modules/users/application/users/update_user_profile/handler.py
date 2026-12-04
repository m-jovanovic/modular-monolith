from __future__ import annotations

from orbit.common.application import Validator
from orbit.common.domain import Result
from orbit.modules.users.application.abstractions.unit_of_work import UsersUnitOfWork
from orbit.modules.users.application.users.update_user_profile.command import UpdateUserProfileCommand
from orbit.modules.users.domain import UserErrors, UserRepository


class UpdateUserProfileCommandHandler:
    def __init__(self, repo: UserRepository, uow: UsersUnitOfWork) -> None:
        self._repo = repo
        self._uow = uow

    async def handle(self, command: UpdateUserProfileCommand) -> Result[None]:
        err = (
            Validator()
            .not_empty_uuid("UserId", command.user_id)
            .not_empty("FirstName", command.first_name)
            .max_length("FirstName", command.first_name, 100)
            .not_empty("LastName", command.last_name)
            .max_length("LastName", command.last_name, 100)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        user = await self._repo.get_by_id(command.user_id)
        if user is None:
            return Result.failure(UserErrors.not_found(command.user_id))

        res = user.update_profile(command.first_name, command.last_name)
        if res.is_failure:
            return res

        self._repo.update(user)
        await self._uow.save_changes()
        return Result.success()
