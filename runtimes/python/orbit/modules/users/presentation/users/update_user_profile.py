from __future__ import annotations

from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel, ConfigDict

from orbit.common.application import AuthContext
from orbit.common.presentation import no_content_response, problem_response, require_permission
from orbit.modules.users.application import UpdateUserProfileCommand, UsersApplication
from orbit.modules.users.presentation.permissions import USERS_READ


class UpdateProfileRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    firstName: str = ""
    lastName: str = ""


def register_update_user_profile_endpoint(router: APIRouter, app_service: UsersApplication) -> None:
    @router.put("/api/users/me/profile", status_code=204)
    async def update_my_profile(
        body: UpdateProfileRequest,
        auth: AuthContext = Depends(require_permission(USERS_READ)),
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
