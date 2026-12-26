from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse

from modular_monolith.common.auth import AuthContext
from modular_monolith.common.database import PostgresQueryExecutor, Query, where_clause
from modular_monolith.common.domain import Result
from modular_monolith.common.kernel import PagedList, normalize_paging
from modular_monolith.common.web import QueryText, problem_response, require_permission
from modular_monolith.modules.users.features.get_user import UserResponse, serialize_user
from modular_monolith.modules.users.features.permissions import USERS_MODIFY


@dataclass(frozen=True)
class GetUsersQuery:
    search_term: str | None = None
    role: str | None = None
    status: str | None = None
    page: int | None = None
    page_size: int | None = None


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
        FROM (
            SELECT id, email, first_name, last_name, is_active, created_at_utc
            FROM users.users
            {where}
            ORDER BY created_at_utc DESC, id DESC
            LIMIT %s OFFSET %s
        ) u
        LEFT JOIN users.user_roles ur ON ur.user_id = u.id
        ORDER BY u.created_at_utc DESC, u.id DESC
    """
    _COUNT_SQL = "SELECT COUNT(*)::int AS total FROM users.users {where}"
    _ROLE_FILTER = "id IN (SELECT r.user_id FROM users.user_roles r WHERE r.role_name = %s::text)"
    _STATUS_FILTER = "(CASE WHEN is_active THEN 'Active' ELSE 'Deactivated' END) = %s::text"
    _SEARCH_FILTER = "(first_name || ' ' || last_name || ' ' || email) COLLATE pg_c_utf8 ILIKE %s::text"

    def __init__(self, db: PostgresQueryExecutor) -> None:
        self._db = db

    async def handle(self, query: GetUsersQuery) -> Result[PagedList[UserResponse]]:
        page, page_size, offset = normalize_paging(query.page, query.page_size)
        search = query.search_term.strip() if query.search_term and query.search_term.strip() else None
        filters: list[Query] = []
        if search is not None:
            filters.append((self._SEARCH_FILTER, (f"%{search}%",)))
        if query.role and query.role.strip():
            filters.append((self._ROLE_FILTER, (query.role.strip(),)))
        if query.status and query.status.strip():
            filters.append((self._STATUS_FILTER, (query.status.strip(),)))
        where, filter_params = where_clause(filters)
        total, rows = await self._db.fetch_page(
            (self._COUNT_SQL.format(where=where), filter_params),
            (self._SQL.format(where=where), (*filter_params, page_size, offset)),
        )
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
        return Result.success(PagedList(items=result, page=page, page_size=page_size, total_count=total))


def register_get_users_endpoint(
    router: APIRouter, handler: Callable[[GetUsersQuery], Awaitable[Result[PagedList[UserResponse]]]]
) -> None:
    @router.get("/api/users")
    async def get_users(
        search: QueryText | None = None,
        role: QueryText | None = None,
        status: QueryText | None = None,
        page: int | None = None,
        pageSize: int | None = None,
        _auth: AuthContext = Depends(require_permission(USERS_MODIFY)),
    ) -> Response:
        res = await handler(GetUsersQuery(search_term=search, role=role, status=status, page=page, page_size=pageSize))
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=res.value.to_json(serialize_user))
