from __future__ import annotations

from orbit.modules.users.presentation.users.change_user_role import (
    ChangeRoleRequest,
    register_change_user_role_endpoint,
)
from orbit.modules.users.presentation.users.get_current_user import register_get_current_user_endpoint
from orbit.modules.users.presentation.users.get_users import register_get_users_endpoint
from orbit.modules.users.presentation.users.serializer import serialize_user
from orbit.modules.users.presentation.users.update_user_profile import (
    UpdateProfileRequest,
    register_update_user_profile_endpoint,
)

__all__ = [
    "ChangeRoleRequest",
    "UpdateProfileRequest",
    "register_change_user_role_endpoint",
    "register_get_current_user_endpoint",
    "register_get_users_endpoint",
    "register_update_user_profile_endpoint",
    "serialize_user",
]
