from __future__ import annotations

from datetime import datetime
from typing import Any
from uuid import UUID

from orbit.common.application import (
    CacheService,
    Clock,
    DbQueryExecutor,
    EventBus,
    ExternalIdentityInfo,
    PermissionsResponse,
)
from orbit.common.domain import Result
from orbit.common.infrastructure import (
    Argon2idPasswordHasher,
    Hs512JwtProvider,
    InboxSql,
    ModuleDatabase,
    OrbitSettings,
    OutboxSql,
)
from orbit.modules.users.application import (
    ChangeUserRoleCommandHandler,
    GetUserPermissionsQueryHandler,
    GetUserQueryHandler,
    GetUsersQueryHandler,
    LoginUserCommandHandler,
    ProvisionExternalUserCommand,
    ProvisionExternalUserCommandHandler,
    RegisterUserCommandHandler,
    UpdateUserProfileCommandHandler,
    UserProfileUpdatedDomainEventHandler,
    UserRegisteredDomainEventHandler,
    UsersApplication,
)
from orbit.modules.users.domain import (
    Permission,
    Role,
    User,
    UserErrors,
    UserProfileUpdatedDomainEvent,
    UserRegisteredDomainEvent,
)

USERS_MIGRATION_DDL = """
CREATE SCHEMA IF NOT EXISTS users;

CREATE TABLE IF NOT EXISTS users.schema_migrations (
    version varchar(150) PRIMARY KEY,
    applied_at_utc timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS users.outbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    trace_parent varchar(128) NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NULL,
    error varchar(2000) NULL
);
CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
    ON users.outbox_messages (processed_on_utc, occurred_on_utc);

CREATE TABLE IF NOT EXISTS users.outbox_message_consumers (
    outbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (outbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS users.inbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS users.inbox_message_consumers (
    inbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (inbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS users.permissions (
    code varchar(100) PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS users.roles (
    name varchar(50) PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS users.role_permissions (
    role_name varchar(50) NOT NULL REFERENCES users.roles(name) ON DELETE CASCADE,
    permission_code varchar(100) NOT NULL REFERENCES users.permissions(code) ON DELETE CASCADE,
    PRIMARY KEY (role_name, permission_code)
);
CREATE INDEX IF NOT EXISTS ix_role_permissions_permission_code ON users.role_permissions (permission_code);

CREATE TABLE IF NOT EXISTS users.users (
    id uuid PRIMARY KEY,
    email varchar(256) NOT NULL,
    first_name varchar(100) NOT NULL,
    last_name varchar(100) NOT NULL,
    password_hash varchar(512) NULL,
    identity_id varchar(128) NOT NULL,
    is_active boolean NOT NULL,
    created_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_users_email ON users.users (email);
CREATE UNIQUE INDEX IF NOT EXISTS ix_users_identity_id ON users.users (identity_id);

CREATE TABLE IF NOT EXISTS users.user_roles (
    user_id uuid NOT NULL REFERENCES users.users(id) ON DELETE CASCADE,
    role_name varchar(50) NOT NULL REFERENCES users.roles(name) ON DELETE CASCADE,
    PRIMARY KEY (user_id, role_name)
);
CREATE INDEX IF NOT EXISTS ix_user_roles_role_name ON users.user_roles (role_name);
"""

_INSERT_PERMISSION_SQL = "INSERT INTO users.permissions (code) VALUES (%s) ON CONFLICT (code) DO NOTHING"
_INSERT_ROLE_SQL = "INSERT INTO users.roles (name) VALUES (%s) ON CONFLICT (name) DO NOTHING"
_INSERT_ROLE_PERM_SQL = (
    "INSERT INTO users.role_permissions (role_name, permission_code) "
    "VALUES (%s, %s) ON CONFLICT (role_name, permission_code) DO NOTHING"
)
_RECORD_MIGRATION_SQL = (
    "INSERT INTO users.schema_migrations (version) VALUES (%s) ON CONFLICT (version) DO NOTHING"
)

_ROLE_GRANTS: dict[str, tuple[str, ...]] = {
    "Admin": Permission.ALL,
    "CatalogManager": (
        Permission.GET_USER,
        Permission.READ_CATALOG,
        Permission.MODIFY_CATALOG,
        Permission.READ_INVENTORY,
        Permission.READ_ORDERS,
        Permission.READ_SYSTEM,
    ),
    "WarehouseOperator": (
        Permission.GET_USER,
        Permission.READ_CATALOG,
        Permission.READ_INVENTORY,
        Permission.MODIFY_INVENTORY,
        Permission.READ_ORDERS,
        Permission.READ_SHIPMENTS,
        Permission.MANAGE_SHIPMENTS,
        Permission.READ_SYSTEM,
    ),
    "Customer": (
        Permission.GET_USER,
        Permission.READ_CATALOG,
        Permission.READ_INVENTORY,
        Permission.READ_ORDERS,
        Permission.CREATE_ORDERS,
        Permission.READ_SHIPMENTS,
    ),
}

_USERS_OUTBOX_SQL = OutboxSql(
    insert_message=(
        "INSERT INTO users.outbox_messages "
        "(id, type, content, trace_parent, occurred_on_utc, processed_on_utc, error) "
        "VALUES (%s, %s, %s::jsonb, %s, %s, NULL, NULL)"
    ),
    fetch_unprocessed=(
        "SELECT id, type, content, trace_parent, occurred_on_utc "
        "FROM users.outbox_messages "
        "WHERE processed_on_utc IS NULL "
        "ORDER BY occurred_on_utc ASC LIMIT %s"
    ),
    check_consumer="SELECT 1 FROM users.outbox_message_consumers WHERE outbox_message_id = %s AND name = %s",
    insert_consumer=(
        "INSERT INTO users.outbox_message_consumers (outbox_message_id, name) "
        "VALUES (%s, %s) ON CONFLICT (outbox_message_id, name) DO NOTHING"
    ),
    mark_processed="UPDATE users.outbox_messages SET processed_on_utc = %s, error = %s WHERE id = %s",
)

_USERS_INBOX_SQL = InboxSql(
    check_consumer="SELECT 1 FROM users.inbox_message_consumers WHERE inbox_message_id = %s AND name = %s",
    insert_message=(
        "INSERT INTO users.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc) "
        "VALUES (%s, %s, %s::jsonb, %s, %s) ON CONFLICT (id) DO NOTHING"
    ),
    insert_consumer="INSERT INTO users.inbox_message_consumers (inbox_message_id, name) VALUES (%s, %s)",
)


async def apply_users_migrations(pool: Any) -> None:
    async with pool.connection() as conn, conn.transaction(), conn.cursor() as cur:
        await cur.execute(USERS_MIGRATION_DDL)
        for perm in Permission.ALL:
            await cur.execute(_INSERT_PERMISSION_SQL, (perm,))
        for role_name, perms in _ROLE_GRANTS.items():
            await cur.execute(_INSERT_ROLE_SQL, (role_name,))
            for perm in perms:
                await cur.execute(_INSERT_ROLE_PERM_SQL, (role_name, perm))
        await cur.execute(_RECORD_MIGRATION_SQL, ("20261202105234_InitialCreate",))


class PostgresUserRepository:
    _SELECT_BY_ID = """
        SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc,
               ur.role_name
        FROM users.users u
        LEFT JOIN users.user_roles ur ON ur.user_id = u.id
        WHERE u.id = %s
    """
    _SELECT_BY_IDENTITY = """
        SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc,
               ur.role_name
        FROM users.users u
        LEFT JOIN users.user_roles ur ON ur.user_id = u.id
        WHERE u.identity_id = %s
    """
    _SELECT_BY_EMAIL = """
        SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc,
               ur.role_name
        FROM users.users u
        LEFT JOIN users.user_roles ur ON ur.user_id = u.id
        WHERE u.email = %s
    """
    _EXISTS_BY_EMAIL = "SELECT 1 FROM users.users WHERE email = %s LIMIT 1"
    _INSERT_USER = """
        INSERT INTO users.users
            (id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc)
        VALUES (%s, %s, %s, %s, %s, %s, %s, %s)
    """
    _UPDATE_USER = """
        UPDATE users.users
        SET email = %s,
            first_name = %s,
            last_name = %s,
            password_hash = %s,
            identity_id = %s,
            is_active = %s
        WHERE id = %s
    """
    _DELETE_ROLES = "DELETE FROM users.user_roles WHERE user_id = %s"
    _INSERT_USER_ROLE = "INSERT INTO users.user_roles (user_id, role_name) VALUES (%s, %s)"

    def __init__(self, module_db: ModuleDatabase) -> None:
        self._db = module_db

    def _rehydrate(self, rows: list[dict[str, Any]]) -> User | None:
        if not rows:
            return None
        head = rows[0]
        roles = [
            role
            for r in rows
            if r["role_name"] and (role := Role.from_name(str(r["role_name"]))) is not None
        ]
        user = User(
            user_id=head["id"],
            email=head["email"],
            first_name=head["first_name"],
            last_name=head["last_name"],
            password_hash=head["password_hash"],
            identity_id=head["identity_id"],
            is_active=bool(head["is_active"]),
            created_at_utc=head["created_at_utc"],
            roles=roles,
        )
        self._db.require_scope().track(user)
        return user

    async def get_by_id(self, user_id: UUID) -> User | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_BY_ID, (user_id,))
            rows = await cur.fetchall()
        return self._rehydrate(list(rows))

    async def get_by_identity_id(self, identity_id: str) -> User | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_BY_IDENTITY, (identity_id,))
            rows = await cur.fetchall()
        return self._rehydrate(list(rows))

    async def get_by_email(self, email: str) -> User | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_BY_EMAIL, (email,))
            rows = await cur.fetchall()
        return self._rehydrate(list(rows))

    async def exists_by_email(self, email: str) -> bool:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._EXISTS_BY_EMAIL, (email,))
            return await cur.fetchone() is not None

    def insert(self, user: User) -> None:
        scope = self._db.require_scope()
        scope.track(user)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._INSERT_USER,
                    (
                        user.id,
                        user.email,
                        user.first_name,
                        user.last_name,
                        user.password_hash,
                        user.identity_id,
                        user.is_active,
                        user.created_at_utc,
                    ),
                )
                for role in user.roles:
                    await cur.execute(self._INSERT_USER_ROLE, (user.id, role.name))

        scope.stage(_op)

    def update(self, user: User) -> None:
        scope = self._db.require_scope()
        scope.track(user)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._UPDATE_USER,
                    (
                        user.email,
                        user.first_name,
                        user.last_name,
                        user.password_hash,
                        user.identity_id,
                        user.is_active,
                        user.id,
                    ),
                )
                await cur.execute(self._DELETE_ROLES, (user.id,))
                for role in user.roles:
                    await cur.execute(self._INSERT_USER_ROLE, (user.id, role.name))

        scope.stage(_op)


class UsersPermissionService:
    CACHE_TTL_SECONDS = 300

    def __init__(
        self,
        users_app: UsersApplication,
        cache: CacheService,
    ) -> None:
        self._users_app = users_app
        self._cache = cache

    async def get_user_permissions(self, identity_id: str) -> Result[PermissionsResponse]:
        cache_key = f"auth:permissions:{identity_id}"
        cached = await self._cache.get(cache_key)
        if isinstance(cached, PermissionsResponse):
            return Result.success(cached)

        res = await self._users_app.get_permissions(identity_id)
        if res.is_success:
            await self._cache.set(cache_key, res.value, self.CACHE_TTL_SECONDS)
        return res

    async def get_or_provision_external_user(
        self, external_identity: ExternalIdentityInfo
    ) -> Result[PermissionsResponse]:
        cache_key = f"auth:permissions:{external_identity.identity_id}"
        cached = await self._cache.get(cache_key)
        if isinstance(cached, PermissionsResponse):
            return Result.success(cached)

        existing = await self._users_app.get_permissions(external_identity.identity_id)
        if existing.is_success:
            await self._cache.set(cache_key, existing.value, self.CACHE_TTL_SECONDS)
            return existing

        provisioned = await self._users_app.provision_external_user(
            ProvisionExternalUserCommand(
                identity_id=external_identity.identity_id,
                email=external_identity.email,
                first_name=external_identity.first_name,
                last_name=external_identity.last_name,
            )
        )
        if provisioned.is_failure:
            return Result.failure(provisioned.error)

        resolved = await self._users_app.get_permissions(external_identity.identity_id)
        if resolved.is_success:
            await self._cache.set(cache_key, resolved.value, self.CACHE_TTL_SECONDS)
        return resolved


def build_users_module(
    pool: Any,
    query_executor: DbQueryExecutor,
    event_bus: EventBus,
    cache: CacheService,
    clock: Clock,
    settings: OrbitSettings,
    jwt_provider: Hs512JwtProvider,
) -> tuple[UsersApplication, ModuleDatabase, UsersPermissionService]:
    module_db = ModuleDatabase(
        pool=pool,
        module_name="Users",
        schema_name="users",
        db_context_name="UsersDbContext",
        outbox_sql=_USERS_OUTBOX_SQL,
        inbox_sql=_USERS_INBOX_SQL,
    )
    repo = PostgresUserRepository(module_db)
    hasher = Argon2idPasswordHasher()

    get_user_q = GetUserQueryHandler(query_executor)
    get_users_q = GetUsersQueryHandler(query_executor)
    get_perms_q = GetUserPermissionsQueryHandler(query_executor)

    register_h = RegisterUserCommandHandler(repo, hasher, clock, module_db)
    provision_h = ProvisionExternalUserCommandHandler(repo, clock, module_db)
    login_h = LoginUserCommandHandler(repo, hasher, jwt_provider, get_perms_q, module_db)
    update_profile_h = UpdateUserProfileCommandHandler(repo, module_db)
    change_role_h = ChangeUserRoleCommandHandler(repo, cache, module_db)

    registered_ev_h = UserRegisteredDomainEventHandler(get_user_q, event_bus)
    profile_ev_h = UserProfileUpdatedDomainEventHandler(event_bus)

    module_db.register_domain_event(
        UserRegisteredDomainEvent,
        "Orbit.Modules.Users.Domain.Users.UserRegisteredDomainEvent",
        serialize=lambda ev: {
            "id": str(ev.id),
            "occurredOnUtc": ev.occurred_on_utc.isoformat(),
            "userId": str(ev.user_id),
        },
        deserialize=lambda d: UserRegisteredDomainEvent(
            id=UUID(d["id"]),
            occurred_on_utc=datetime.fromisoformat(d["occurredOnUtc"]),
            user_id=UUID(d["userId"]),
        ),
        handlers=[("UserRegisteredDomainEventHandler", registered_ev_h.handle)],
    )
    module_db.register_domain_event(
        UserProfileUpdatedDomainEvent,
        "Orbit.Modules.Users.Domain.Users.UserProfileUpdatedDomainEvent",
        serialize=lambda ev: {
            "id": str(ev.id),
            "occurredOnUtc": ev.occurred_on_utc.isoformat(),
            "userId": str(ev.user_id),
            "firstName": ev.first_name,
            "lastName": ev.last_name,
        },
        deserialize=lambda d: UserProfileUpdatedDomainEvent(
            id=UUID(d["id"]),
            occurred_on_utc=datetime.fromisoformat(d["occurredOnUtc"]),
            user_id=UUID(d["userId"]),
            first_name=str(d["firstName"]),
            last_name=str(d["lastName"]),
        ),
        handlers=[("UserProfileUpdatedDomainEventHandler", profile_ev_h.handle)],
    )

    users_app = UsersApplication(
        is_oidc_mode=settings.is_oidc_mode,
        local_register_disabled_error=UserErrors.LOCAL_AUTH_DISABLED_REGISTER,
        local_login_disabled_error=UserErrors.LOCAL_AUTH_DISABLED_LOGIN,
        register_user=module_db.wrap_command(register_h.handle),
        provision_external_user=module_db.wrap_command(provision_h.handle),
        login_user=module_db.wrap_command(login_h.handle),
        update_profile=module_db.wrap_command(update_profile_h.handle),
        change_role=module_db.wrap_command(change_role_h.handle),
        get_user=get_user_q.handle,
        get_users=get_users_q.handle,
        get_permissions=get_perms_q.handle,
    )
    perm_service = UsersPermissionService(users_app, cache)
    return users_app, module_db, perm_service
