from __future__ import annotations

from typing import Any

from orbit.common.presentation import format_utc
from orbit.modules.users.application import UserResponse


def serialize_user(user: UserResponse) -> dict[str, Any]:
    return {
        "id": str(user.id),
        "email": user.email,
        "firstName": user.first_name,
        "lastName": user.last_name,
        "isActive": user.is_active,
        "createdAtUtc": format_utc(user.created_at_utc),
        "roles": user.roles,
    }
