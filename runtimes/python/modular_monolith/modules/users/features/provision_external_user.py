from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.application import Clock, Validator
from modular_monolith.common.domain import Result
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.users.database.user_repository import UserRepository
from modular_monolith.modules.users.domain import Role, User, UserErrors


@dataclass(frozen=True)
class ProvisionExternalUserCommand:
    identity_id: str
    email: str
    first_name: str
    last_name: str


class ProvisionExternalUserCommandHandler:
    def __init__(self, repo: UserRepository, clock: Clock, db: ModuleDatabase) -> None:
        self._repo = repo
        self._clock = clock
        self._db = db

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
            return Result.failure(UserErrors.EMAIL_ALREADY_IN_USE)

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
        await self._db.save_changes()
        return Result.success(created.value.id)
