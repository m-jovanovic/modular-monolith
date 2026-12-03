from __future__ import annotations

from typing import Any
from uuid import UUID

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict

from orbit.common.application import AuthContext
from orbit.common.presentation import (
    format_utc,
    no_content_response,
    problem_response,
    require_permission,
)
from orbit.modules.users.application import (
    ChangeUserRoleCommand,
    LoginUserCommand,
    RegisterUserCommand,
    UpdateUserProfileCommand,
    UserResponse,
    UsersApplication,
)


class RegisterUserRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    email: str = ""
    password: str = ""
    firstName: str = ""
    lastName: str = ""


class LoginUserRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    email: str = ""
    password: str = ""


class UpdateProfileRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    firstName: str = ""
    lastName: str = ""


class ChangeRoleRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    roleName: str = ""


def _serialize_user(user: UserResponse) -> dict[str, Any]:
    return {
        "id": str(user.id),
        "email": user.email,
        "firstName": user.first_name,
        "lastName": user.last_name,
        "isActive": user.is_active,
        "createdAtUtc": format_utc(user.created_at_utc),
        "roles": user.roles,
    }


def create_users_router(app_service: UsersApplication) -> APIRouter:
    router = APIRouter(tags=["Users"])

    @router.post("/api/users/register", status_code=201)
    async def register_user(body: RegisterUserRequest) -> Response:
        if app_service.is_oidc_mode:
            return problem_response(app_service.local_register_disabled_error)

        res = await app_service.register_user(
            RegisterUserCommand(
                email=body.email,
                password=body.password,
                first_name=body.firstName,
                last_name=body.lastName,
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(
            status_code=201,
            content={"userId": str(res.value)},
            headers={"Location": f"/api/users/{res.value}"},
        )

    @router.post("/api/users/login")
    async def login_user(body: LoginUserRequest) -> Response:
        if app_service.is_oidc_mode:
            return problem_response(app_service.local_login_disabled_error)

        res = await app_service.login_user(LoginUserCommand(email=body.email, password=body.password))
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

    @router.get("/api/users/me")
    async def get_current_user(auth: AuthContext = Depends(require_permission("users:read"))) -> Response:
        res = await app_service.get_user(auth.user_id)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=_serialize_user(res.value))

    @router.get("/api/users")
    async def get_users(_auth: AuthContext = Depends(require_permission("users:modify"))) -> Response:
        res = await app_service.get_users()
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=[_serialize_user(u) for u in res.value])

    @router.put("/api/users/me/profile", status_code=204)
    async def update_my_profile(
        body: UpdateProfileRequest,
        auth: AuthContext = Depends(require_permission("users:read")),
    ) -> Response:
        res = await app_service.update_profile(
            UpdateUserProfileCommand(
                user_id=auth.user_id,
                first_name=body.firstName,
                last_name=body.lastName,
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()

    @router.put("/api/users/{user_id}/role", status_code=204)
    async def change_user_role(
        user_id: UUID,
        body: ChangeRoleRequest,
        _auth: AuthContext = Depends(require_permission("users:modify")),
    ) -> Response:
        res = await app_service.change_role(ChangeUserRoleCommand(user_id=user_id, role_name=body.roleName))
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()

    return router
