from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel, ConfigDict

from orbit.common.application import AuthContext
from orbit.common.presentation import no_content_response, problem_response, require_permission
from orbit.modules.users.application import ChangeUserRoleCommand, UsersApplication
from orbit.modules.users.presentation.permissions import USERS_MODIFY


class ChangeRoleRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    roleName: str = ""


def register_change_user_role_endpoint(router: APIRouter, app_service: UsersApplication) -> None:
    @router.put("/api/users/{user_id}/role", status_code=204)
    async def change_user_role(
        user_id: UUID,
        body: ChangeRoleRequest,
        _auth: AuthContext = Depends(require_permission(USERS_MODIFY)),
    ) -> Response:
        res = await app_service.change_role(ChangeUserRoleCommand(user_id=user_id, role_name=body.roleName))
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()
