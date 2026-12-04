from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from orbit.common.application import PermissionsResponse
from orbit.common.domain import Error, Result
from orbit.modules.users.application.abstractions import (
    JwtProvider,
    PasswordHasher,
    UsersUnitOfWork,
)
from orbit.modules.users.application.authentication import (
    AuthTokenResponse,
    LoginUserCommand,
    LoginUserCommandHandler,
    ProvisionExternalUserCommand,
    ProvisionExternalUserCommandHandler,
    RegisterUserCommand,
    RegisterUserCommandHandler,
    UserRegisteredDomainEventHandler,
)
from orbit.modules.users.application.users import (
    ChangeUserRoleCommand,
    ChangeUserRoleCommandHandler,
    GetUserPermissionsQuery,
    GetUserPermissionsQueryHandler,
    GetUserQuery,
    GetUserQueryHandler,
    GetUsersQuery,
    GetUsersQueryHandler,
    UpdateUserProfileCommand,
    UpdateUserProfileCommandHandler,
    UserProfileUpdatedDomainEventHandler,
    UserResponse,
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


__all__ = [
    "AuthTokenResponse",
    "ChangeUserRoleCommand",
    "ChangeUserRoleCommandHandler",
    "GetUserPermissionsQuery",
    "GetUserPermissionsQueryHandler",
    "GetUserQuery",
    "GetUserQueryHandler",
    "GetUsersQuery",
    "GetUsersQueryHandler",
    "JwtProvider",
    "LoginUserCommand",
    "LoginUserCommandHandler",
    "PasswordHasher",
    "ProvisionExternalUserCommand",
    "ProvisionExternalUserCommandHandler",
    "RegisterUserCommand",
    "RegisterUserCommandHandler",
    "UpdateUserProfileCommand",
    "UpdateUserProfileCommandHandler",
    "UserProfileUpdatedDomainEventHandler",
    "UserRegisteredDomainEventHandler",
    "UserResponse",
    "UsersApplication",
    "UsersUnitOfWork",
]
