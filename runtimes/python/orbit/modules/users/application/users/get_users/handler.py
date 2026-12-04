from __future__ import annotations

from uuid import UUID

from orbit.common.application import DbQueryExecutor
from orbit.common.domain import Result
from orbit.modules.users.application.users.get_user.response import UserResponse


class GetUsersQueryHandler:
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
        ORDER BY u.created_at_utc DESC
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self) -> Result[list[UserResponse]]:
        rows = await self._db.fetch_all(self._SQL)
        ordered_ids: list[UUID] = []
        grouped: dict[UUID, list[dict[str, object]]] = {}
        for row in rows:
            uid: UUID = row["id"]
            if uid not in grouped:
                ordered_ids.append(uid)
                grouped[uid] = []
            grouped[uid].append(row)

        result: list[UserResponse] = []
        for uid in ordered_ids:
            group = grouped[uid]
            head = group[0]
            roles = sorted({str(r["role_name"]) for r in group if r["role_name"]})
            result.append(
                UserResponse(
                    id=uid,
                    email=str(head["email"]),
                    first_name=str(head["first_name"]),
                    last_name=str(head["last_name"]),
                    is_active=bool(head["is_active"]),
                    created_at_utc=head["created_at_utc"],  # type: ignore[arg-type]
                    roles=roles,
                )
            )
        return Result.success(result)
