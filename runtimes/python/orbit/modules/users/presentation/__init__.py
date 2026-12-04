from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator, Callable

from fastapi import APIRouter, Depends, HTTPException

from orbit.modules.users.application import UsersApplication
from orbit.modules.users.presentation.authentication import (
    LoginUserRequest,
    RegisterUserRequest,
    register_login_user_endpoint,
    register_register_user_endpoint,
)
from orbit.modules.users.presentation.users import (
    ChangeRoleRequest,
    UpdateProfileRequest,
    register_change_user_role_endpoint,
    register_get_current_user_endpoint,
    register_get_users_endpoint,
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
    register_register_user_endpoint(password_router, app_service)
    register_login_user_endpoint(password_router, app_service)
    router.include_router(password_router)
    register_get_current_user_endpoint(router, app_service)
    register_get_users_endpoint(router, app_service)
    register_update_user_profile_endpoint(router, app_service)
    register_change_user_role_endpoint(router, app_service)
    return router


__all__ = [
    "ChangeRoleRequest",
    "LoginUserRequest",
    "RegisterUserRequest",
    "UpdateProfileRequest",
    "create_users_router",
]
