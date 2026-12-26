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
		web.WriteOK(w, res, err)
	}
}

// readUsersPage folds the page's rows (one per user and role) into one response per user.
func readUsersPage(rows pgx.Rows) ([]UserResponse, error) {
	// The page is ordered by creation time and ID. The role key is unique per user.
	result := make([]UserResponse, 0)
	var current *UserResponse
	for rows.Next() {
		var uid uuid.UUID
		var email, firstName, lastName string
		var isActive bool
		var createdAt time.Time
		var roleName *string
		if err := rows.Scan(&uid, &email, &firstName, &lastName, &isActive, &createdAt, &roleName); err != nil {
			return nil, err
		}
		id := uid.String()
		if current == nil || current.ID != id {
			result = append(result, UserResponse{
				ID:           id,
				Email:        email,
				FirstName:    firstName,
				LastName:     lastName,
				IsActive:     isActive,
				CreatedAtUTC: domain.FormatUTC(createdAt),
				Roles:        []string{},
			})
			current = &result[len(result)-1]
		}
		if roleName != nil && *roleName != "" {
			current.Roles = append(current.Roles, *roleName)
		}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}

	for i := range result {
		sort.Strings(result[i].Roles)
	}
	return result, nil
}
