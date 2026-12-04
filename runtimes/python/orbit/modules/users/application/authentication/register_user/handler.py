from __future__ import annotations

import asyncio
from uuid import UUID

from orbit.common.application import Clock, Validator
from orbit.common.domain import Result
from orbit.modules.users.application.abstractions.password_hasher import PasswordHasher
from orbit.modules.users.application.abstractions.unit_of_work import UsersUnitOfWork
from orbit.modules.users.application.authentication.register_user.command import RegisterUserCommand
from orbit.modules.users.domain import Role, User, UserErrors, UserRepository


class RegisterUserCommandHandler:
    def __init__(
        self,
        repo: UserRepository,
        password_hasher: PasswordHasher,
        clock: Clock,
        uow: UsersUnitOfWork,
    ) -> None:
        self._repo = repo
        self._hasher = password_hasher
        self._clock = clock
        self._uow = uow

    async def handle(self, command: RegisterUserCommand) -> Result[UUID]:
        err = (
            Validator()
            .not_empty("Email", command.email)
            .email("Email", command.email)
            .max_length("Email", command.email, 256)
            .not_empty("Password", command.password)
            .min_length("Password", command.password, 8)
            .max_length("Password", command.password, 128)
            .not_empty("FirstName", command.first_name)
            .max_length("FirstName", command.first_name, 100)
            .not_empty("LastName", command.last_name)
            .max_length("LastName", command.last_name, 100)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        normalized_email = command.email.strip().lower()
        if await self._repo.exists_by_email(normalized_email):
            return Result.failure(UserErrors.EMAIL_ALREADY_IN_USE)

        target_role = (
            Role.CUSTOMER
            if not command.role_name or not command.role_name.strip()
            else Role.from_name(command.role_name.strip())
        )
        if target_role is None:
            return Result.failure(UserErrors.invalid_role(command.role_name or ""))

        pw_hash = await asyncio.to_thread(self._hasher.hash_password, command.password)
        created = User.create(
            email=normalized_email,
            first_name=command.first_name,
            last_name=command.last_name,
            password_hash=pw_hash,
            initial_role=target_role,
            created_at_utc=self._clock.now_utc(),
        )
        if created.is_failure:
            return Result.failure(created.error)

        self._repo.insert(created.value)
        await self._uow.save_changes()
        return Result.success(created.value.id)
