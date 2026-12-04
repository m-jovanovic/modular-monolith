from __future__ import annotations

import asyncio

from orbit.common.application import Validator
from orbit.common.domain import Result
from orbit.modules.users.application.abstractions.jwt_provider import JwtProvider
from orbit.modules.users.application.abstractions.password_hasher import PasswordHasher
from orbit.modules.users.application.abstractions.unit_of_work import UsersUnitOfWork
from orbit.modules.users.application.authentication.login_user.command import LoginUserCommand
from orbit.modules.users.application.authentication.login_user.response import AuthTokenResponse
from orbit.modules.users.application.users.get_user_permissions.handler import GetUserPermissionsQueryHandler
from orbit.modules.users.domain import UserErrors, UserRepository

_DUMMY_ARGON2ID_HASH = (
    "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$ZQGE5cINHkJEr8WLJJ+pZuuJIGyZXKzd6vwppSnqIYE"
)


class LoginUserCommandHandler:
    def __init__(
        self,
        repo: UserRepository,
        password_hasher: PasswordHasher,
        jwt_provider: JwtProvider,
        permissions_query: GetUserPermissionsQueryHandler,
        uow: UsersUnitOfWork | None = None,
    ) -> None:
        self._repo = repo
        self._hasher = password_hasher
        self._jwt = jwt_provider
        self._permissions_query = permissions_query
        self._uow = uow

    async def handle(self, command: LoginUserCommand) -> Result[AuthTokenResponse]:
        err = (
            Validator()
            .not_empty("Email", command.email)
            .email("Email", command.email)
            .not_empty("Password", command.password)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        normalized_email = command.email.strip().lower()
        user = await self._repo.get_by_email(normalized_email)
        if user is None or not user.password_hash:
            await asyncio.to_thread(self._hasher.verify_password, command.password, _DUMMY_ARGON2ID_HASH)
            return Result.failure(UserErrors.INVALID_CREDENTIALS)

        if not await asyncio.to_thread(self._hasher.verify_password, command.password, user.password_hash):
            return Result.failure(UserErrors.INVALID_CREDENTIALS)

        if not user.is_active:
            return Result.failure(UserErrors.DEACTIVATED)

        if not user.password_hash.startswith("$argon2id$") and self._uow is not None:
            user.password_hash = await asyncio.to_thread(self._hasher.hash_password, command.password)
            self._repo.update(user)
            await self._uow.save_changes()

        roles = sorted(r.name for r in user.roles)
        token = self._jwt.create_token(user.id, user.identity_id, user.email, roles)
        perms_res = await self._permissions_query.handle(user.identity_id)
        permissions = sorted(perms_res.value.permissions) if perms_res.is_success else []

        return Result.success(
            AuthTokenResponse(
                access_token=token,
                user_id=user.id,
                email=user.email,
                first_name=user.first_name,
                last_name=user.last_name,
                roles=roles,
                permissions=permissions,
            )
        )
