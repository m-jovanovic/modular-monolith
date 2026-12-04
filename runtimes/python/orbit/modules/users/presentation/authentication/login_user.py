from __future__ import annotations

from fastapi import APIRouter, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict

from orbit.common.presentation import problem_response
from orbit.modules.users.application import LoginUserCommand, UsersApplication


class LoginUserRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    email: str = ""
    password: str = ""


def register_login_user_endpoint(router: APIRouter, app_service: UsersApplication) -> None:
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
