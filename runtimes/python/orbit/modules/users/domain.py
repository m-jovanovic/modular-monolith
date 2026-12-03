from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass
from datetime import datetime
from typing import ClassVar, Protocol
from uuid import UUID, uuid4

from orbit.common.domain import DomainEvent, Entity, Error, Result


@dataclass(frozen=True)
class Role:
    name: str

    ADMIN: ClassVar[Role]
    CATALOG_MANAGER: ClassVar[Role]
    WAREHOUSE_OPERATOR: ClassVar[Role]
    CUSTOMER: ClassVar[Role]

    @staticmethod
    def from_name(name: str) -> Role | None:
        mapping = {
            "Admin": Role.ADMIN,
            "CatalogManager": Role.CATALOG_MANAGER,
            "WarehouseOperator": Role.WAREHOUSE_OPERATOR,
            "Customer": Role.CUSTOMER,
        }
        return mapping.get(name)


Role.ADMIN = Role("Admin")
Role.CATALOG_MANAGER = Role("CatalogManager")
Role.WAREHOUSE_OPERATOR = Role("WarehouseOperator")
Role.CUSTOMER = Role("Customer")


class Permission:
    GET_USER = "users:read"
    MODIFY_USER = "users:modify"
    READ_CATALOG = "catalog:read"
    MODIFY_CATALOG = "catalog:modify"
    READ_INVENTORY = "inventory:read"
    MODIFY_INVENTORY = "inventory:modify"
    READ_ORDERS = "orders:read"
    CREATE_ORDERS = "orders:create"
    MANAGE_ORDERS = "orders:manage"
    READ_SHIPMENTS = "shipments:read"
    MANAGE_SHIPMENTS = "shipments:manage"
    READ_SYSTEM = "system:read"

    ALL: ClassVar[tuple[str, ...]] = (
        GET_USER,
        MODIFY_USER,
        READ_CATALOG,
        MODIFY_CATALOG,
        READ_INVENTORY,
        MODIFY_INVENTORY,
        READ_ORDERS,
        CREATE_ORDERS,
        MANAGE_ORDERS,
        READ_SHIPMENTS,
        MANAGE_SHIPMENTS,
        READ_SYSTEM,
    )


@dataclass(frozen=True)
class UserRegisteredDomainEvent(DomainEvent):
    user_id: UUID


@dataclass(frozen=True)
class UserProfileUpdatedDomainEvent(DomainEvent):
    user_id: UUID
    first_name: str
    last_name: str


class UserErrors:
    EMAIL_ALREADY_IN_USE = Error.conflict(
        "Users.EmailAlreadyInUse",
        "The specified email address is already registered.",
    )
    INVALID_CREDENTIALS = Error.problem(
        "Users.InvalidCredentials",
        "Invalid email or password.",
    )
    DEACTIVATED = Error.problem(
        "Users.Deactivated",
        "This user account has been deactivated.",
    )
    LOCAL_AUTH_DISABLED_REGISTER = Error.problem(
        "Users.LocalAuthDisabled",
        "Local password registration is disabled when Authentication:Mode is set to 'Oidc'. "
        "Authenticate via your configured Identity Provider.",
    )
    LOCAL_AUTH_DISABLED_LOGIN = Error.problem(
        "Users.LocalAuthDisabled",
        "Local password login is disabled when Authentication:Mode is set to 'Oidc'. "
        "Obtain a bearer token from your configured Identity Provider.",
    )

    @staticmethod
    def not_found(user_id: UUID) -> Error:
        return Error.not_found("Users.NotFound", f"The user with identifier '{user_id}' was not found.")

    @staticmethod
    def invalid_role(role_name: str) -> Error:
        return Error.problem("Users.InvalidRole", f"The role '{role_name}' is not recognized.")


class User(Entity):
    def __init__(
        self,
        user_id: UUID,
        email: str,
        first_name: str,
        last_name: str,
        password_hash: str | None,
        identity_id: str,
        is_active: bool,
        created_at_utc: datetime,
        roles: list[Role],
    ) -> None:
        super().__init__()
        self.id = user_id
        self.email = email
        self.first_name = first_name
        self.last_name = last_name
        self.password_hash = password_hash
        self.identity_id = identity_id
        self.is_active = is_active
        self.created_at_utc = created_at_utc
        self._roles: list[Role] = list(roles)

    @property
    def roles(self) -> tuple[Role, ...]:
        return tuple(self._roles)

    @staticmethod
    def create(
        email: str,
        first_name: str,
        last_name: str,
        password_hash: str,
        initial_role: Role,
        created_at_utc: datetime,
    ) -> Result[User]:
        if not email or not email.strip():
            return Result.failure(Error.problem("Users.InvalidEmail", "Email is required."))
        uid = uuid4()
        user = User(
            user_id=uid,
            email=email.strip().lower(),
            first_name=first_name.strip(),
            last_name=last_name.strip(),
            password_hash=password_hash,
            identity_id=str(uid),
            is_active=True,
            created_at_utc=created_at_utc,
            roles=[initial_role],
        )
        user._raise(UserRegisteredDomainEvent(user_id=uid))
        return Result.success(user)

    @staticmethod
    def create_from_external_identity(
        identity_id: str,
        email: str,
        first_name: str,
        last_name: str,
        initial_role: Role,
        created_at_utc: datetime,
    ) -> Result[User]:
        if not identity_id or not identity_id.strip():
            return Result.failure(Error.problem("Users.InvalidIdentityId", "External identity subject is required."))
        if not email or not email.strip():
            return Result.failure(Error.problem("Users.InvalidEmail", "Email is required."))
        uid = uuid4()
        user = User(
            user_id=uid,
            email=email.strip().lower(),
            first_name=first_name.strip(),
            last_name=last_name.strip(),
            password_hash=None,
            identity_id=identity_id.strip(),
            is_active=True,
            created_at_utc=created_at_utc,
            roles=[initial_role],
        )
        user._raise(UserRegisteredDomainEvent(user_id=uid))
        return Result.success(user)

    def link_external_identity(self, identity_id: str) -> None:
        if identity_id and identity_id.strip():
            self.identity_id = identity_id.strip()

    def update_profile(self, first_name: str, last_name: str) -> Result[None]:
        trimmed_first = first_name.strip()
        trimmed_last = last_name.strip()
        if self.first_name == trimmed_first and self.last_name == trimmed_last:
            return Result.success()
        self.first_name = trimmed_first
        self.last_name = trimmed_last
        self._raise(
            UserProfileUpdatedDomainEvent(
                user_id=self.id,
                first_name=self.first_name,
                last_name=self.last_name,
            )
        )
        return Result.success()

    def set_single_role(self, role: Role) -> None:
        self._roles.clear()
        self._roles.append(role)


class UserRepository(Protocol):
    async def get_by_id(self, user_id: UUID) -> User | None: ...
    async def get_by_identity_id(self, identity_id: str) -> User | None: ...
    async def get_by_email(self, email: str) -> User | None: ...
    async def exists_by_email(self, email: str) -> bool: ...
    def insert(self, user: User) -> None: ...
    def update(self, user: User) -> None: ...


class UsersUnitOfWork(Protocol):
    async def save_changes(self) -> int: ...


class PasswordHasher(Protocol):
    def hash_password(self, password: str, salt: bytes | None = None) -> str: ...
    def verify_password(self, password: str, password_hash: str) -> bool: ...


class JwtProvider(Protocol):
    def create_token(self, user_id: UUID, identity_id: str, email: str, roles: Sequence[str]) -> str: ...
