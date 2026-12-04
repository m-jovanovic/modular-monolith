from __future__ import annotations

from fastapi import APIRouter, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict

from orbit.common.presentation import problem_response
from orbit.modules.users.application import RegisterUserCommand, UsersApplication


class RegisterUserRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    email: str = ""
    password: str = ""
    firstName: str = ""
    lastName: str = ""


def register_register_user_endpoint(router: APIRouter, app_service: UsersApplication) -> None:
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
