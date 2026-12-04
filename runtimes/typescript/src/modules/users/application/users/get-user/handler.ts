import type { DbQueryExecutor, QueryHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { UserErrors } from "../../../domain/index.js";
import type { UserFlatSqlRow } from "../../abstractions/user-row.js";
import type { GetUserQuery } from "./query.js";
import type { UserResponse } from "./response.js";

export function createGetUserQueryHandler(db: DbQueryExecutor): QueryHandler<GetUserQuery, UserResponse> {
  return {
    async handle(query: GetUserQuery): Promise<Result<UserResponse>> {
      const sql = `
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
        WHERE u.id = $1::uuid
      `;
      const rows = await db.query<UserFlatSqlRow>(sql, [query.userId]);
      const first = rows[0];
      if (!first) {
        return Result.fail<UserResponse>(UserErrors.notFound(query.userId));
      }

      const roles = Array.from(
        new Set(rows.map((r) => r.role_name).filter((r): r is string => Boolean(r && r.trim()))),
      ).sort();

      return Result.ok({
        id: first.id,
        email: first.email,
        firstName: first.first_name,
        lastName: first.last_name,
        isActive: Boolean(first.is_active),
        createdAtUtc: new Date(first.created_at_utc).toISOString(),
        roles,
      });
    },
  };
}
