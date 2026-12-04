import type { DbQueryExecutor, QueryHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import type { UserFlatSqlRow } from "../../abstractions/user-row.js";
import type { UserResponse } from "../get-user/response.js";
import type { GetUsersQuery } from "./query.js";

export function createGetUsersQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetUsersQuery, readonly UserResponse[]> {
  return {
    async handle(_query: GetUsersQuery): Promise<Result<readonly UserResponse[]>> {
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
        ORDER BY u.created_at_utc DESC
      `;
      const rows = await db.query<UserFlatSqlRow>(sql);
      const grouped = new Map<string, { head: UserFlatSqlRow; roles: Set<string> }>();

      for (const row of rows) {
        let entry = grouped.get(row.id);
        if (!entry) {
          entry = { head: row, roles: new Set<string>() };
          grouped.set(row.id, entry);
        }
        if (row.role_name && row.role_name.trim().length > 0) {
          entry.roles.add(row.role_name);
        }
      }

      const users: UserResponse[] = Array.from(grouped.values()).map(({ head, roles }) => ({
        id: head.id,
        email: head.email,
        firstName: head.first_name,
        lastName: head.last_name,
        isActive: Boolean(head.is_active),
        createdAtUtc: new Date(head.created_at_utc).toISOString(),
        roles: Array.from(roles).sort(),
      }));

      return Result.ok(users);
    },
  };
}
