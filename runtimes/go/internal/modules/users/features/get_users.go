package features

import (
	"context"
	"net/http"
	"sort"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
)

type GetUsersQuery struct {
	Search   string
	Role     string
	Status   string
	Page     int
	PageSize int
}

type GetUsersHandler struct {
	pool *pgxpool.Pool
}

func NewGetUsersHandler(pool *pgxpool.Pool) *GetUsersHandler {
	return &GetUsersHandler{pool: pool}
}

func (h *GetUsersHandler) Handle(ctx context.Context, query GetUsersQuery) (domain.Result[domain.PagedList[UserResponse]], error) {
	page, pageSize, offset := domain.NormalizePaging(query.Page, query.PageSize)
	var filter common.QueryFilter
	if term := strings.TrimSpace(query.Search); term != "" {
		filter.AddValue("(first_name || ' ' || last_name || ' ' || email) COLLATE pg_c_utf8 ILIKE $?", "%"+term+"%")
	}
	if role := strings.TrimSpace(query.Role); role != "" {
		filter.AddValue("id IN (SELECT r.user_id FROM users.user_roles r WHERE r.role_name = $?)", role)
	}
	if status := strings.TrimSpace(query.Status); status != "" {
		filter.AddValue("(CASE WHEN is_active THEN 'Active' ELSE 'Deactivated' END) = $?", status)
	}
	pageSQL := `
		SELECT u.id, u.email, u.first_name, u.last_name, u.is_active, u.created_at_utc, ur.role_name
		FROM (
			SELECT id, email, first_name, last_name, is_active, created_at_utc
			FROM users.users
			` + filter.Where() + `
			ORDER BY created_at_utc DESC, id DESC
			LIMIT ` + filter.Placeholder(1) + ` OFFSET ` + filter.Placeholder(2) + `
		) u
		LEFT JOIN users.user_roles ur ON ur.user_id = u.id
		ORDER BY u.created_at_utc DESC, u.id DESC`

	var totalCount int
	var list []UserResponse

	// The count and the page go in one batch: one pooled connection and one round trip.
	batch := &pgx.Batch{}
	batch.Queue(`SELECT COUNT(*)::int FROM users.users `+filter.Where(), filter.Args()...).QueryRow(func(row pgx.Row) error {
		return row.Scan(&totalCount)
	})
	batch.Queue(pageSQL, filter.Args(pageSize, offset)...).Query(func(rows pgx.Rows) (err error) {
		list, err = readUsersPage(rows)
		return err
	})
	if err := h.pool.SendBatch(ctx, batch).Close(); err != nil {
		return domain.Result[domain.PagedList[UserResponse]]{}, err
	}
	return domain.Success(domain.NewPagedList(list, page, pageSize, totalCount)), nil
}

func GetUsersEndpoint(h *GetUsersHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		page, pageSize, ok := web.PagingFromQuery(w, q)
		if !ok {
			return
		}
		res, err := h.Handle(r.Context(), GetUsersQuery{Search: q.Get("search"), Role: q.Get("role"), Status: q.Get("status"), Page: page, PageSize: pageSize})
		if err != nil {
			web.WriteUnexpectedError(w, err)
			return
		}
		if res.IsFailure() {
			web.WriteProblem(w, res.Error())
			return
		}
		web.WriteJSON(w, http.StatusOK, res.Value())
	}
}

// readUsersPage folds the page's rows (one per user and role) into one response per user.
func readUsersPage(rows pgx.Rows) ([]UserResponse, error) {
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
