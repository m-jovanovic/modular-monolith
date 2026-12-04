from __future__ import annotations

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse

from orbit.common.application import AuthContext
from orbit.common.presentation import problem_response, require_permission
from orbit.modules.users.application import UsersApplication
from orbit.modules.users.presentation.permissions import USERS_READ
from orbit.modules.users.presentation.users.serializer import serialize_user


def register_get_current_user_endpoint(router: APIRouter, app_service: UsersApplication) -> None:
    @router.get("/api/users/me")
    async def get_current_user(auth: AuthContext = Depends(require_permission(USERS_READ))) -> Response:
        res = await app_service.get_user(auth.user_id)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=serialize_user(res.value))
