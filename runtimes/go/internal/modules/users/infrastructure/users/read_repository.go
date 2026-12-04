package users

import (
	"context"
	"sort"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	usersapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application"
)

func (s *Store) QueryUserByID(ctx context.Context, id uuid.UUID) (*usersapp.UserResponse, error) {
	const sql = `
		SELECT u.id, u.email, u.first_name, u.last_name, u.is_active, u.created_at_utc, ur.role_name
		FROM users.users u
		LEFT JOIN users.user_roles ur ON ur.user_id = u.id
		WHERE u.id = $1`

	rows, err := s.pool.Query(ctx, sql, id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var found bool
	var resp usersapp.UserResponse
	roleSet := make(map[string]struct{})
	for rows.Next() {
		var uid uuid.UUID
		var email, firstName, lastName string
		var isActive bool
		var createdAt time.Time
		var roleName *string
		if err := rows.Scan(&uid, &email, &firstName, &lastName, &isActive, &createdAt, &roleName); err != nil {
			return nil, err
		}
		if !found {
			found = true
			resp = usersapp.UserResponse{
				ID:           uid.String(),
				Email:        email,
				FirstName:    firstName,
				LastName:     lastName,
				IsActive:     isActive,
				CreatedAtUTC: domain.FormatUTC(createdAt),
			}
		}
		if roleName != nil && *roleName != "" {
			roleSet[*roleName] = struct{}{}
		}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if !found {
		return nil, nil
	}
	roles := make([]string, 0, len(roleSet))
	for r := range roleSet {
		roles = append(roles, r)
	}
	sort.Strings(roles)
	resp.Roles = roles
	return &resp, nil
}

func (s *Store) QueryAllUsers(ctx context.Context) ([]usersapp.UserResponse, error) {
	const sql = `
		SELECT u.id, u.email, u.first_name, u.last_name, u.is_active, u.created_at_utc, ur.role_name
		FROM users.users u
		LEFT JOIN users.user_roles ur ON ur.user_id = u.id
		ORDER BY u.created_at_utc DESC`

	rows, err := s.pool.Query(ctx, sql)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	type agg struct {
		resp  usersapp.UserResponse
		roles map[string]struct{}
	}
	order := make([]uuid.UUID, 0)
	byID := make(map[uuid.UUID]*agg)

	for rows.Next() {
		var uid uuid.UUID
		var email, firstName, lastName string
		var isActive bool
		var createdAt time.Time
		var roleName *string
		if err := rows.Scan(&uid, &email, &firstName, &lastName, &isActive, &createdAt, &roleName); err != nil {
			return nil, err
		}
		entry, exists := byID[uid]
		if !exists {
			entry = &agg{
				resp: usersapp.UserResponse{
					ID:           uid.String(),
					Email:        email,
					FirstName:    firstName,
					LastName:     lastName,
					IsActive:     isActive,
					CreatedAtUTC: domain.FormatUTC(createdAt),
				},
				roles: make(map[string]struct{}),
			}
			byID[uid] = entry
			order = append(order, uid)
		}
		if roleName != nil && *roleName != "" {
			entry.roles[*roleName] = struct{}{}
		}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}

	result := make([]usersapp.UserResponse, 0, len(order))
	for _, uid := range order {
		entry := byID[uid]
		roles := make([]string, 0, len(entry.roles))
		for r := range entry.roles {
			roles = append(roles, r)
		}
		sort.Strings(roles)
		entry.resp.Roles = roles
		result = append(result, entry.resp)
	}
	return result, nil
}

func (s *Store) QueryUserPermissions(ctx context.Context, identityID string) (application.UserPermissions, bool, error) {
	const sql = `
		SELECT DISTINCT u.id, rp.permission_code
		FROM users.users u
		JOIN users.user_roles ur ON ur.user_id = u.id
		JOIN users.role_permissions rp ON rp.role_name = ur.role_name
		WHERE u.identity_id = $1 AND u.is_active = TRUE`

	rows, err := s.pool.Query(ctx, sql, identityID)
	if err != nil {
		return application.UserPermissions{}, false, err
	}
	defer rows.Close()

	var found bool
	var uid uuid.UUID
	perms := make(map[string]struct{})
	for rows.Next() {
		var p string
		if err := rows.Scan(&uid, &p); err != nil {
			return application.UserPermissions{}, false, err
		}
		found = true
		perms[p] = struct{}{}
	}
	if err := rows.Err(); err != nil {
		return application.UserPermissions{}, false, err
	}
	if !found {
		return application.UserPermissions{}, false, nil
	}
	return application.UserPermissions{UserID: uid, Permissions: perms}, true, nil
}
