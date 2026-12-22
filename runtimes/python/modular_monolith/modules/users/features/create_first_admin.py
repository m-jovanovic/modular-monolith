from __future__ import annotations

import asyncio
from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.auth import Argon2idPasswordHasher
from modular_monolith.common.domain import Result
from modular_monolith.modules.users.database.users_db import UsersDb
from modular_monolith.modules.users.domain import Role, UserErrors
from modular_monolith.modules.users.features.register_user import RegisterUserCommand, RegisterUserCommandHandler


@dataclass(frozen=True)
class CreateFirstAdminCommand:
    """The operator's configuration. No endpoint sends it."""

    email: str
    password: str


class CreateFirstAdminCommandHandler:
    """Gives a new installation its first administrator. It does nothing once any active user has the Admin
    role, so the configuration can stay in place."""

    def __init__(
        self, password_hasher: Argon2idPasswordHasher, register_user: RegisterUserCommandHandler, db: UsersDb
    ) -> None:
        self._hasher = password_hasher
        self._register_user = register_user
        self._db = db

    async def handle(self, command: CreateFirstAdminCommand) -> Result[bool]:
        """True when it created or promoted the administrator, False when there already is one."""
        if await self._db.admin_exists():
            return Result.success(False)

        registered = await self._register_user.handle_with_role(
            RegisterUserCommand(command.email, command.password, first_name="First", last_name="Administrator"),
            Role.ADMIN,
        )
        if registered.is_success:
            return Result.success(True)
        if registered.error != UserErrors.EMAIL_ALREADY_IN_USE:
            return Result.failure(registered.error)

        # Registration is open and emails are not verified, so the email alone proves nothing. Only an account
        # that also has the configured password belongs to the operator. A worker process that lost the
        # registration to another one ends here too: the password matches and the promotion finds the winner.
        user = await self._db.get_user_by_email(command.email.strip().lower())
        if (
            user is None
            or not user.is_active
            or not user.password_hash
            or not await asyncio.to_thread(self._hasher.verify_password, command.password, user.password_hash)
        ):
            return Result.failure(UserErrors.FIRST_ADMIN_EMAIL_TAKEN)
        return Result.success(await promote_to_admin(self._db, user.id))


async def promote_to_admin(db: UsersDb, user_id: UUID) -> bool:
    """Replaces an active user's roles with Admin while there is no administrator. The check runs under the
    user's row lock, so of two processes that promote the same user only one returns True."""
    async with db.transaction_scope():
        user = await db.get_user_for_update(user_id)
        if user is None or not user.is_active or await db.admin_exists():
            return False
        user.set_single_role(Role.ADMIN)
        db.replace_roles(user)
        await db.save_changes()
    return True
