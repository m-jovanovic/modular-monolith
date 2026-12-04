from __future__ import annotations

from datetime import datetime
from typing import Any
from uuid import UUID

from orbit.common.application import CacheService, Clock, DbQueryExecutor, EventBus
from orbit.common.infrastructure import (
    Argon2idPasswordHasher,
    Hs512JwtProvider,
    ModuleDatabase,
    OrbitSettings,
)
from orbit.modules.users.application import (
    ChangeUserRoleCommandHandler,
    GetUserPermissionsQueryHandler,
    GetUserQueryHandler,
    GetUsersQueryHandler,
    LoginUserCommandHandler,
    ProvisionExternalUserCommandHandler,
    RegisterUserCommandHandler,
    UpdateUserProfileCommandHandler,
    UserProfileUpdatedDomainEventHandler,
    UserRegisteredDomainEventHandler,
    UsersApplication,
)
from orbit.modules.users.domain import (
    UserErrors,
    UserProfileUpdatedDomainEvent,
    UserRegisteredDomainEvent,
)
from orbit.modules.users.infrastructure.authorization import UsersPermissionService
from orbit.modules.users.infrastructure.database import USERS_MIGRATION_DDL, USERS_SCHEMA, apply_users_migrations
from orbit.modules.users.infrastructure.inbox import USERS_INBOX_SQL
from orbit.modules.users.infrastructure.outbox import USERS_OUTBOX_SQL
from orbit.modules.users.infrastructure.users import PostgresUserRepository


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
        schema_name=USERS_SCHEMA,
        db_context_name="UsersDbContext",
        outbox_sql=USERS_OUTBOX_SQL,
        inbox_sql=USERS_INBOX_SQL,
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


__all__ = [
    "PostgresUserRepository",
    "USERS_MIGRATION_DDL",
    "USERS_SCHEMA",
    "UsersPermissionService",
    "apply_users_migrations",
    "build_users_module",
]
