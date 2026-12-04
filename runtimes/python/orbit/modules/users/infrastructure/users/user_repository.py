from __future__ import annotations

from typing import Any
from uuid import UUID

from orbit.common.infrastructure import ModuleDatabase
from orbit.modules.users.domain import Role, User


class PostgresUserRepository:
    _SELECT_BY_ID = """
        SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc,
               ur.role_name
        FROM users.users u
        LEFT JOIN users.user_roles ur ON ur.user_id = u.id
        WHERE u.id = %s
    """
    _SELECT_BY_IDENTITY = """
        SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc,
               ur.role_name
        FROM users.users u
        LEFT JOIN users.user_roles ur ON ur.user_id = u.id
        WHERE u.identity_id = %s
    """
    _SELECT_BY_EMAIL = """
        SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc,
               ur.role_name
        FROM users.users u
        LEFT JOIN users.user_roles ur ON ur.user_id = u.id
        WHERE u.email = %s
    """
    _EXISTS_BY_EMAIL = "SELECT 1 FROM users.users WHERE email = %s LIMIT 1"
    _INSERT_USER = """
        INSERT INTO users.users
            (id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc)
        VALUES (%s, %s, %s, %s, %s, %s, %s, %s)
    """
    _UPDATE_USER = """
        UPDATE users.users
        SET email = %s,
            first_name = %s,
            last_name = %s,
            password_hash = %s,
            identity_id = %s,
            is_active = %s
        WHERE id = %s
    """
    _DELETE_ROLES = "DELETE FROM users.user_roles WHERE user_id = %s"
    _INSERT_USER_ROLE = "INSERT INTO users.user_roles (user_id, role_name) VALUES (%s, %s)"

    def __init__(self, module_db: ModuleDatabase) -> None:
        self._db = module_db

    def _rehydrate(self, rows: list[dict[str, Any]]) -> User | None:
        if not rows:
            return None
        head = rows[0]
        roles = [
            role
            for r in rows
            if r["role_name"] and (role := Role.from_name(str(r["role_name"]))) is not None
        ]
        user = User(
            user_id=head["id"],
            email=head["email"],
            first_name=head["first_name"],
            last_name=head["last_name"],
            password_hash=head["password_hash"],
            identity_id=head["identity_id"],
            is_active=bool(head["is_active"]),
            created_at_utc=head["created_at_utc"],
            roles=roles,
        )
        self._db.require_scope().track(user)
        return user

    async def get_by_id(self, user_id: UUID) -> User | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_BY_ID, (user_id,))
            rows = await cur.fetchall()
        return self._rehydrate(list(rows))

    async def get_by_identity_id(self, identity_id: str) -> User | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_BY_IDENTITY, (identity_id,))
            rows = await cur.fetchall()
        return self._rehydrate(list(rows))

    async def get_by_email(self, email: str) -> User | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_BY_EMAIL, (email,))
            rows = await cur.fetchall()
        return self._rehydrate(list(rows))

    async def exists_by_email(self, email: str) -> bool:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._EXISTS_BY_EMAIL, (email,))
            return await cur.fetchone() is not None

    def insert(self, user: User) -> None:
        scope = self._db.require_scope()
        scope.track(user)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._INSERT_USER,
                    (
                        user.id,
                        user.email,
                        user.first_name,
                        user.last_name,
                        user.password_hash,
                        user.identity_id,
                        user.is_active,
                        user.created_at_utc,
                    ),
                )
                for role in user.roles:
                    await cur.execute(self._INSERT_USER_ROLE, (user.id, role.name))

        scope.stage(_op)

    def update(self, user: User) -> None:
        scope = self._db.require_scope()
        scope.track(user)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._UPDATE_USER,
                    (
                        user.email,
                        user.first_name,
                        user.last_name,
                        user.password_hash,
                        user.identity_id,
                        user.is_active,
                        user.id,
                    ),
                )
                await cur.execute(self._DELETE_ROLES, (user.id,))
                for role in user.roles:
                    await cur.execute(self._INSERT_USER_ROLE, (user.id, role.name))

        scope.stage(_op)
