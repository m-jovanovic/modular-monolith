from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from datetime import datetime
from uuid import UUID

from orbit.common.application import (
    CacheService,
    Clock,
    DbQueryExecutor,
    EventBus,
    OrbitException,
    PermissionsResponse,
    Validator,
)
from orbit.common.domain import Error, Result
from orbit.modules.users.domain import (
    JwtProvider,
    PasswordHasher,
    Role,
    User,
    UserErrors,
    UserProfileUpdatedDomainEvent,
    UserRegisteredDomainEvent,
    UserRepository,
    UsersUnitOfWork,
)
from orbit.modules.users.integration_events import (
    UserProfileUpdatedIntegrationEvent,
    UserRegisteredIntegrationEvent,
)


@dataclass(frozen=True)
class UserResponse:
    id: UUID
    email: str
    first_name: str
    last_name: str
    is_active: bool
    created_at_utc: datetime
    roles: list[str]


@dataclass(frozen=True)
class AuthTokenResponse:
    access_token: str
    user_id: UUID
    email: str
    first_name: str
    last_name: str
    roles: list[str]
    permissions: list[str]


@dataclass(frozen=True)
class RegisterUserCommand:
    email: str
    password: str
    first_name: str
    last_name: str
    role_name: str | None = None


@dataclass(frozen=True)
class ProvisionExternalUserCommand:
    identity_id: str
    email: str
    first_name: str
    last_name: str


@dataclass(frozen=True)
class LoginUserCommand:
    email: str
    password: str


@dataclass(frozen=True)
class UpdateUserProfileCommand:
    user_id: UUID
    first_name: str
    last_name: str


@dataclass(frozen=True)
class ChangeUserRoleCommand:
    user_id: UUID
    role_name: str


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

        pw_hash = self._hasher.hash_password(command.password)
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
            self._hasher.verify_password(command.password, _DUMMY_ARGON2ID_HASH)
            return Result.failure(UserErrors.INVALID_CREDENTIALS)

        if not self._hasher.verify_password(command.password, user.password_hash):
            return Result.failure(UserErrors.INVALID_CREDENTIALS)

        if not user.is_active:
            return Result.failure(UserErrors.DEACTIVATED)

        if not user.password_hash.startswith("$argon2id$") and self._uow is not None:
            user.password_hash = self._hasher.hash_password(command.password)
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


class GetUserQueryHandler:
    _SQL = """
        SELECT
            u.id,
            u.email,
            u.first_name,
            u.last_name,
            u.is_active,
            u.created_at_utc,
            ur.role_name
        FROM users.users u
        LEFT JOIN users.user_roles ur ON ur.user_id = u.id
        WHERE u.id = %s
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, user_id: UUID) -> Result[UserResponse]:
        rows = await self._db.fetch_all(self._SQL, (user_id,))
        if not rows:
            return Result.failure(UserErrors.not_found(user_id))
        head = rows[0]
        roles = sorted({str(r["role_name"]) for r in rows if r["role_name"]})
        return Result.success(
            UserResponse(
                id=head["id"],
                email=head["email"],
                first_name=head["first_name"],
                last_name=head["last_name"],
                is_active=bool(head["is_active"]),
                created_at_utc=head["created_at_utc"],
                roles=roles,
            )
        )


class GetUsersQueryHandler:
    _SQL = """
        SELECT
            u.id,
            u.email,
            u.first_name,
            u.last_name,
            u.is_active,
            u.created_at_utc,
            ur.role_name
        FROM users.users u
        LEFT JOIN users.user_roles ur ON ur.user_id = u.id
        ORDER BY u.created_at_utc DESC
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self) -> Result[list[UserResponse]]:
        rows = await self._db.fetch_all(self._SQL)
        ordered_ids: list[UUID] = []
        grouped: dict[UUID, list[dict[str, object]]] = {}
        for row in rows:
            uid: UUID = row["id"]
            if uid not in grouped:
                ordered_ids.append(uid)
                grouped[uid] = []
            grouped[uid].append(row)

        result: list[UserResponse] = []
        for uid in ordered_ids:
            group = grouped[uid]
            head = group[0]
            roles = sorted({str(r["role_name"]) for r in group if r["role_name"]})
            result.append(
                UserResponse(
                    id=uid,
                    email=str(head["email"]),
                    first_name=str(head["first_name"]),
                    last_name=str(head["last_name"]),
                    is_active=bool(head["is_active"]),
                    created_at_utc=head["created_at_utc"],  # type: ignore[arg-type]
                    roles=roles,
                )
            )
        return Result.success(result)


class GetUserPermissionsQueryHandler:
    _SQL = """
        SELECT DISTINCT
            u.id AS user_id,
            rp.permission_code AS permission
        FROM users.users u
        JOIN users.user_roles ur ON ur.user_id = u.id
        JOIN users.role_permissions rp ON rp.role_name = ur.role_name
        WHERE u.identity_id = %s AND u.is_active = TRUE
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, identity_id: str) -> Result[PermissionsResponse]:
        rows = await self._db.fetch_all(self._SQL, (identity_id,))
        if not rows:
            return Result.failure(
                Error.not_found(
                    "Users.PermissionsNotFound",
                    f"No active permissions found for identity '{identity_id}'.",
                )
            )
        user_id: UUID = rows[0]["user_id"]
        perms = frozenset(str(r["permission"]) for r in rows)
        return Result.success(PermissionsResponse(user_id=user_id, permissions=perms))


class UserRegisteredDomainEventHandler:
    def __init__(self, get_user: GetUserQueryHandler, event_bus: EventBus) -> None:
        self._get_user = get_user
        self._event_bus = event_bus

    async def handle(self, domain_event: UserRegisteredDomainEvent) -> None:
        res = await self._get_user.handle(domain_event.user_id)
        if res.is_failure:
            raise OrbitException("GetUserQuery", res.error)
        u = res.value
        await self._event_bus.publish(
            UserRegisteredIntegrationEvent(
                id=domain_event.id,
                occurred_on_utc=domain_event.occurred_on_utc,
                user_id=u.id,
                email=u.email,
                first_name=u.first_name,
                last_name=u.last_name,
            )
        )


class UserProfileUpdatedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, domain_event: UserProfileUpdatedDomainEvent) -> None:
        await self._event_bus.publish(
            UserProfileUpdatedIntegrationEvent(
                id=domain_event.id,
                occurred_on_utc=domain_event.occurred_on_utc,
                user_id=domain_event.user_id,
                first_name=domain_event.first_name,
                last_name=domain_event.last_name,
            )
        )


@dataclass(frozen=True)
class UsersApplication:
    is_oidc_mode: bool
    local_register_disabled_error: Error
    local_login_disabled_error: Error
    register_user: Callable[[RegisterUserCommand], Awaitable[Result[UUID]]]
    provision_external_user: Callable[[ProvisionExternalUserCommand], Awaitable[Result[UUID]]]
    login_user: Callable[[LoginUserCommand], Awaitable[Result[AuthTokenResponse]]]
    update_profile: Callable[[UpdateUserProfileCommand], Awaitable[Result[None]]]
    change_role: Callable[[ChangeUserRoleCommand], Awaitable[Result[None]]]
    get_user: Callable[[UUID], Awaitable[Result[UserResponse]]]
    get_users: Callable[[], Awaitable[Result[list[UserResponse]]]]
    get_permissions: Callable[[str], Awaitable[Result[PermissionsResponse]]]
