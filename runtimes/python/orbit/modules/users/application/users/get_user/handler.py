from __future__ import annotations

from uuid import UUID

from orbit.common.application import DbQueryExecutor
from orbit.common.domain import Result
from orbit.modules.users.application.users.get_user.response import UserResponse
from orbit.modules.users.domain import UserErrors


class GetUserQueryHandler:
    _SQL = """
        SELECT
            u.id,
            u.email,
            u.first_name,
            u.last_name,
            u.is_active,
            u.created_at_utc,
            ur.role_name
        FROM users.users u
        LEFT JOIN users.user_roles ur ON ur.user_id = u.id
        WHERE u.id = %s
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, user_id: UUID) -> Result[UserResponse]:
        rows = await self._db.fetch_all(self._SQL, (user_id,))
        if not rows:
            return Result.failure(UserErrors.not_found(user_id))
        head = rows[0]
        roles = sorted({str(r["role_name"]) for r in rows if r["role_name"]})
        return Result.success(
            UserResponse(
                id=head["id"],
                email=head["email"],
                first_name=head["first_name"],
                last_name=head["last_name"],
                is_active=bool(head["is_active"]),
                created_at_utc=head["created_at_utc"],
                roles=roles,
            )
        )
