from __future__ import annotations

from uuid import UUID

from orbit.common.application import Clock, Validator
from orbit.common.domain import Result
from orbit.modules.users.application.abstractions.unit_of_work import UsersUnitOfWork
from orbit.modules.users.application.authentication.provision_external_user.command import (
    ProvisionExternalUserCommand,
)
from orbit.modules.users.domain import Role, User, UserRepository


class ProvisionExternalUserCommandHandler:
    def __init__(self, repo: UserRepository, clock: Clock, uow: UsersUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: ProvisionExternalUserCommand) -> Result[UUID]:
        err = (
            Validator()
            .not_empty("IdentityId", command.identity_id)
            .max_length("IdentityId", command.identity_id, 128)
            .not_empty("Email", command.email)
            .max_length("Email", command.email, 256)
            .not_empty("FirstName", command.first_name)
            .max_length("FirstName", command.first_name, 100)
            .not_empty("LastName", command.last_name)
            .max_length("LastName", command.last_name, 100)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        by_identity = await self._repo.get_by_identity_id(command.identity_id.strip())
        if by_identity is not None:
            return Result.success(by_identity.id)

        normalized_email = command.email.strip().lower()
        by_email = await self._repo.get_by_email(normalized_email)
        if by_email is not None:
            by_email.link_external_identity(command.identity_id)
            self._repo.update(by_email)
            await self._uow.save_changes()
            return Result.success(by_email.id)

        created = User.create_from_external_identity(
            identity_id=command.identity_id,
            email=normalized_email,
            first_name=command.first_name,
            last_name=command.last_name,
            initial_role=Role.CUSTOMER,
            created_at_utc=self._clock.now_utc(),
        )
        if created.is_failure:
            return Result.failure(created.error)

        self._repo.insert(created.value)
        await self._uow.save_changes()
        return Result.success(created.value.id)
