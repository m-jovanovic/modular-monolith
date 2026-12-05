import type { DbQueryExecutor } from "../../../common/application/index.js";
import { Result } from "../../../common/domain/index.js";
import type { UserFlatSqlRow } from "./user-row.js";
import type { UserResponse } from "./get-user.js";
import type { Hono } from "hono";
import { type OrbitHttpEnv, requirePermission, resultProblemResponse } from "../../../common/presentation/index.js";
import { USERS_MODIFY_PERMISSION } from "./permissions.js";

export type GetUsersQuery = Record<string, never>;

export class GetUsersQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(_query: GetUsersQuery): Promise<Result<readonly UserResponse[]>> {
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
    const rows = await this.db.query<UserFlatSqlRow>(sql);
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
  }
}

export function registerGetUsersEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly getUsersHandler: GetUsersQueryHandler;
  },
): void {
  router.get("/api/users", requirePermission(USERS_MODIFY_PERMISSION), async (c) => {
    const result = await deps.getUsersHandler.handle({});
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
