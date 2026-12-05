package features

import (
	"context"
	"net/http"
	"sort"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
)

type GetUsersQuery struct{}

type GetUsersHandler struct {
	pool *pgxpool.Pool
}

func NewGetUsersHandler(pool *pgxpool.Pool) *GetUsersHandler {
	return &GetUsersHandler{pool: pool}
}

func (h *GetUsersHandler) Handle(ctx context.Context, _ GetUsersQuery) (domain.Result[[]UserResponse], error) {
	list, err := queryAllUsers(ctx, h.pool)
	if err != nil {
		return domain.Result[[]UserResponse]{}, err
	}
	if list == nil {
		list = make([]UserResponse, 0)
	}
	return domain.Success(list), nil
}

func GetUsersEndpoint(h *GetUsersHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		res, err := h.Handle(r.Context(), GetUsersQuery{})
		if err != nil {
			presentation.WriteUnexpectedError(w, err)
			return
		}
		if res.IsFailure() {
			presentation.WriteProblem(w, res.Error())
			return
		}
		presentation.WriteJSON(w, http.StatusOK, res.Value())
	}
}

func queryAllUsers(ctx context.Context, pool *pgxpool.Pool) ([]UserResponse, error) {
	const sql = `
		SELECT u.id, u.email, u.first_name, u.last_name, u.is_active, u.created_at_utc, ur.role_name
		FROM users.users u
		LEFT JOIN users.user_roles ur ON ur.user_id = u.id
		ORDER BY u.created_at_utc DESC`

	rows, err := pool.Query(ctx, sql)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	type agg struct {
		resp  UserResponse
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
				resp: UserResponse{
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

	result := make([]UserResponse, 0, len(order))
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
