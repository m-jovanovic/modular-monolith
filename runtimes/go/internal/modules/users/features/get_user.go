package features

import (
	"context"
	"net/http"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

type GetUserQuery struct {
	UserID uuid.UUID
}

type UserResponse struct {
	ID           string   `json:"id"`
	Email        string   `json:"email"`
	FirstName    string   `json:"firstName"`
	LastName     string   `json:"lastName"`
	IsActive     bool     `json:"isActive"`
	CreatedAtUTC string   `json:"createdAtUtc"`
	Roles        []string `json:"roles"`
}

type GetUserHandler struct {
	pool *pgxpool.Pool
}

func NewGetUserHandler(pool *pgxpool.Pool) *GetUserHandler {
	return &GetUserHandler{pool: pool}
}

func (h *GetUserHandler) Handle(ctx context.Context, query GetUserQuery) (domain.Result[UserResponse], error) {
	resp, err := queryUserByID(ctx, h.pool, query.UserID)
	if err != nil {
		return domain.Result[UserResponse]{}, err
	}
	if resp == nil {
		return domain.Failure[UserResponse](usersdomain.ErrUserNotFound(query.UserID)), nil
	}
	return domain.Success(*resp), nil
}

func GetCurrentUserEndpoint(h *GetUserHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		principal, ok := auth.PrincipalFromContext(r.Context())
		if !ok {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}

		res, err := h.Handle(r.Context(), GetUserQuery{UserID: principal.UserID})
		web.WriteOK(w, res, err)
	}
}

func queryUserByID(ctx context.Context, pool *pgxpool.Pool, id uuid.UUID) (*UserResponse, error) {
	const sql = `
		SELECT u.id, u.email, u.first_name, u.last_name, u.is_active, u.created_at_utc, ur.role_name
		FROM users.users u
		LEFT JOIN users.user_roles ur ON ur.user_id = u.id
		WHERE u.id = $1`

	rows, err := pool.Query(ctx, sql, id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	found, err := readUsersPage(rows)
	if err != nil || len(found) == 0 {
		return nil, err
	}
	return &found[0], nil
}
