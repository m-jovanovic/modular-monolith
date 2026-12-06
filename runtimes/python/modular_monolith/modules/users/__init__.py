from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator, Callable
from datetime import datetime
from typing import Any
from uuid import UUID

from fastapi import APIRouter, Depends, HTTPException

from modular_monolith.common.application import CacheService, Clock, DbQueryExecutor, EventBus
from modular_monolith.common.infrastructure import AppSettings, Argon2idPasswordHasher, Hs512JwtProvider, ModuleDatabase
from modular_monolith.modules.users.database.inbox_sql import USERS_INBOX_SQL
from modular_monolith.modules.users.database.migrations import apply_users_migrations
from modular_monolith.modules.users.database.outbox_sql import USERS_OUTBOX_SQL
from modular_monolith.modules.users.database.schema import USERS_SCHEMA
from modular_monolith.modules.users.database.user_repository import UserRepository
from modular_monolith.modules.users.domain import UserErrors, UserProfileUpdatedDomainEvent, UserRegisteredDomainEvent
from modular_monolith.modules.users.features.application import UsersApplication
from modular_monolith.modules.users.features.change_user_role import (
    ChangeUserRoleCommandHandler,
    register_change_user_role_endpoint,
)
from modular_monolith.modules.users.features.get_user import GetUserQueryHandler, register_get_current_user_endpoint
from modular_monolith.modules.users.features.get_user_permissions import GetUserPermissionsQueryHandler
from modular_monolith.modules.users.features.get_users import GetUsersQueryHandler, register_get_users_endpoint
from modular_monolith.modules.users.features.login_user import (
    LoginUserCommandHandler,
    register_login_user_endpoint,
)
from modular_monolith.modules.users.features.permission_service import UsersPermissionService
from modular_monolith.modules.users.features.provision_external_user import ProvisionExternalUserCommandHandler
from modular_monolith.modules.users.features.register_user import (
    RegisterUserCommand,
    RegisterUserCommandHandler,
    UserRegisteredDomainEventHandler,
    register_register_user_endpoint,
)
from modular_monolith.modules.users.features.update_user_profile import (
    UpdateUserProfileCommandHandler,
    UserProfileUpdatedDomainEventHandler,
    register_update_user_profile_endpoint,
)


def password_request_limit(capacity: int = 4) -> Callable[[], AsyncIterator[None]]:
    slots = asyncio.Semaphore(capacity)

    async def limit() -> AsyncIterator[None]:
        if slots.locked():
            raise HTTPException(status_code=429, headers={"Retry-After": "1"})
        async with slots:
            yield

    return limit


def create_users_router(app_service: UsersApplication) -> APIRouter:
    router = APIRouter(tags=["Users"])
    password_router = APIRouter(dependencies=[Depends(password_request_limit())])
    register_register_user_endpoint(
        password_router, app_service.is_oidc_mode, app_service.local_register_disabled_error, app_service.register_user
    )
    register_login_user_endpoint(
        password_router, app_service.is_oidc_mode, app_service.local_login_disabled_error, app_service.login_user
    )
    router.include_router(password_router)
    register_get_current_user_endpoint(router, app_service.get_user)
    register_get_users_endpoint(router, app_service.get_users)
    register_update_user_profile_endpoint(router, app_service.update_profile)
    register_change_user_role_endpoint(router, app_service.change_role)
    return router


def build_users_module(
    pool: Any,
    query_executor: DbQueryExecutor,
    event_bus: EventBus,
    cache: CacheService,
    clock: Clock,
    settings: AppSettings,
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
    repo = UserRepository(module_db)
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
        "ModularMonolith.Modules.Users.Domain.Users.UserRegisteredDomainEvent",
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
        "ModularMonolith.Modules.Users.Domain.Users.UserProfileUpdatedDomainEvent",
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
    "RegisterUserCommand",
    "UsersApplication",
    "UsersPermissionService",
    "apply_users_migrations",
    "build_users_module",
    "create_users_router",
    "password_request_limit",
]
