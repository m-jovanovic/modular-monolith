from __future__ import annotations

import asyncio
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from fastapi import APIRouter, Response
from fastapi.responses import JSONResponse

from modular_monolith.common.auth import Argon2idPasswordHasher, Hs512JwtProvider
from modular_monolith.common.database import PostgresQueryExecutor
from modular_monolith.common.domain import Result
from modular_monolith.common.kernel import Validator
from modular_monolith.common.web import RequestModel, problem_response
from modular_monolith.modules.users.domain import Role, UserErrors


@dataclass(frozen=True)
class LoginUserCommand:
    email: str
    password: str


@dataclass(frozen=True)
class AuthTokenResponse:
    access_token: str
    user_id: UUID
    email: str
    first_name: str
    last_name: str
    roles: list[str]
    permissions: list[str]


_DUMMY_ARGON2ID_HASH = (
    "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY"
)


class LoginUserCommandHandler:
    def __init__(
        self,
        password_hasher: Argon2idPasswordHasher,
        jwt_provider: Hs512JwtProvider,
        db: PostgresQueryExecutor,
    ) -> None:
        self._hasher = password_hasher
        self._jwt = jwt_provider
        self._db = db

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
        # The read returns its connection to the pool before Argon2id spends tens of milliseconds of CPU.
        user = await self._db.fetch_one(
            "SELECT id, identity_id, password_hash FROM users.users WHERE email = %s", (normalized_email,)
        )
        if user is None or not user["password_hash"]:
            await asyncio.to_thread(self._hasher.verify_password, command.password, _DUMMY_ARGON2ID_HASH)
            return Result.failure(UserErrors.INVALID_CREDENTIALS)

        if not await asyncio.to_thread(self._hasher.verify_password, command.password, user["password_hash"]):
            return Result.failure(UserErrors.INVALID_CREDENTIALS)

        # A role change or deactivation can commit during hashing. Read the active account and grants together.
        rows = await self._db.fetch_all(
            """
            SELECT u.email, u.first_name, u.last_name, ur.role_name, rp.permission_code
            FROM users.users u
            LEFT JOIN users.user_roles ur ON ur.user_id = u.id
            LEFT JOIN users.role_permissions rp ON rp.role_name = ur.role_name
            WHERE u.id = %s AND u.identity_id = %s AND u.is_active
            """,
            (user["id"], user["identity_id"]),
        )
        if not rows:
            return Result.failure(UserErrors.DEACTIVATED)

        current = rows[0]
        roles = sorted({r["role_name"] for r in rows if r["role_name"] and Role.from_name(r["role_name"])})
        permissions = sorted({r["permission_code"] for r in rows if r["permission_code"] is not None})
        token = self._jwt.create_token(user["id"], user["identity_id"], current["email"], roles)
        return Result.success(
            AuthTokenResponse(
                access_token=token,
                user_id=user["id"],
                email=current["email"],
                first_name=current["first_name"],
                last_name=current["last_name"],
                roles=roles,
                permissions=permissions,
            )
        )


class LoginUserRequest(RequestModel):
    email: str = ""
    password: str = ""


def register_login_user_endpoint(
    router: APIRouter,
    is_oidc_mode: bool,
    handler: Callable[[LoginUserCommand], Awaitable[Result[AuthTokenResponse]]],
) -> None:
    @router.post("/api/users/login")
    async def login_user(body: LoginUserRequest) -> Response:
        if is_oidc_mode:
            return problem_response(UserErrors.LOCAL_AUTH_DISABLED_LOGIN)

        res = await handler(LoginUserCommand(email=body.email, password=body.password))
        if res.is_failure:
            return problem_response(res.error)
        tok = res.value
        return JSONResponse(
            status_code=200,
            content={
                "accessToken": tok.access_token,
                "userId": str(tok.user_id),
                "email": tok.email,
                "firstName": tok.first_name,
                "lastName": tok.last_name,
                "roles": tok.roles,
                "permissions": tok.permissions,
            },
        )
