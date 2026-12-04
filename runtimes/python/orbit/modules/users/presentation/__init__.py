from __future__ import annotations

from fastapi import APIRouter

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


def create_users_router(app_service: UsersApplication) -> APIRouter:
    router = APIRouter(tags=["Users"])
    register_register_user_endpoint(router, app_service)
    register_login_user_endpoint(router, app_service)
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
