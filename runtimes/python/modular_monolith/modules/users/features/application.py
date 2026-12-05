from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.application import PermissionsResponse
from modular_monolith.common.domain import Error, Result
from modular_monolith.modules.users.features.change_user_role import ChangeUserRoleCommand
from modular_monolith.modules.users.features.get_user import UserResponse
from modular_monolith.modules.users.features.login_user import AuthTokenResponse, LoginUserCommand
from modular_monolith.modules.users.features.provision_external_user import (
    ProvisionExternalUserCommand,
)
from modular_monolith.modules.users.features.register_user import (
    RegisterUserCommand,
)
from modular_monolith.modules.users.features.update_user_profile import (
    UpdateUserProfileCommand,
)


@dataclass(frozen=True)
class UsersApplication:
    is_oidc_mode: bool
    local_register_disabled_error: Error
    local_login_disabled_error: Error
    register_user: Callable[[RegisterUserCommand], Awaitable[Result[UUID]]]
    provision_external_user: Callable[[ProvisionExternalUserCommand], Awaitable[Result[UUID]]]
    login_user: Callable[[LoginUserCommand], Awaitable[Result[AuthTokenResponse]]]
    update_profile: Callable[[UpdateUserProfileCommand], Awaitable[Result[None]]]
    change_role: Callable[[ChangeUserRoleCommand], Awaitable[Result[None]]]
    get_user: Callable[[UUID], Awaitable[Result[UserResponse]]]
    get_users: Callable[[], Awaitable[Result[list[UserResponse]]]]
    get_permissions: Callable[[str], Awaitable[Result[PermissionsResponse]]]
