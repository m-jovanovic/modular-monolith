package features

import (
	"context"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
)

func queryUserPermissions(ctx context.Context, pool *pgxpool.Pool, identityID string) (auth.UserPermissions, bool, error) {
	const sql = `
		SELECT DISTINCT u.id, rp.permission_code
		FROM users.users u
		JOIN users.user_roles ur ON ur.user_id = u.id
		JOIN users.role_permissions rp ON rp.role_name = ur.role_name
		WHERE u.identity_id = $1 AND u.is_active = TRUE`

	rows, err := pool.Query(ctx, sql, identityID)
	if err != nil {
		return auth.UserPermissions{}, false, err
	}
	defer rows.Close()

	var found bool
	var uid uuid.UUID
	perms := make(map[string]struct{})
	for rows.Next() {
		var p string
		if err := rows.Scan(&uid, &p); err != nil {
			return auth.UserPermissions{}, false, err
		}
		found = true
		perms[p] = struct{}{}
	}
	if err := rows.Err(); err != nil {
		return auth.UserPermissions{}, false, err
	}
	if !found {
		return auth.UserPermissions{}, false, nil
	}
	return auth.UserPermissions{UserID: uid, Permissions: perms}, true, nil
}
