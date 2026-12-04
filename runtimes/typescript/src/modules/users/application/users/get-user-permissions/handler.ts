import type {
  DbQueryExecutor,
  PermissionsResponse,
  QueryHandler,
} from "../../../../../common/application/index.js";
import { Errors, Result } from "../../../../../common/domain/index.js";
import type { GetUserPermissionsQuery } from "./query.js";

interface PermissionRow extends Record<string, unknown> {
  user_id: string;
  permission: string;
}

export function createGetUserPermissionsQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetUserPermissionsQuery, PermissionsResponse> {
  return {
    async handle(query: GetUserPermissionsQuery): Promise<Result<PermissionsResponse>> {
      const sql = `
        SELECT DISTINCT
          u.id AS user_id,
          rp.permission_code AS permission
        FROM users.users u
        JOIN users.user_roles ur ON ur.user_id = u.id
        JOIN users.role_permissions rp ON rp.role_name = ur.role_name
        WHERE u.identity_id = $1 AND u.is_active = TRUE
      `;
      const rows = await db.query<PermissionRow>(sql, [query.identityId]);
      const first = rows[0];
      if (!first) {
        return Result.fail<PermissionsResponse>(
          Errors.notFound(
            "Users.PermissionsNotFound",
            `No active permissions found for identity '${query.identityId}'.`,
          ),
        );
      }

      return Result.ok({
        userId: first.user_id,
        permissions: new Set(rows.map((r) => r.permission)),
      });
    },
  };
}
