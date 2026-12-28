package features

import (
	"context"
	"errors"
	"net/http"
	"strings"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

type LoginUserCommand struct {
	Email    string
	Password string
}

type AuthTokenResponse struct {
	AccessToken string   `json:"accessToken"`
	UserID      string   `json:"userId"`
	Email       string   `json:"email"`
	FirstName   string   `json:"firstName"`
	LastName    string   `json:"lastName"`
	Roles       []string `json:"roles"`
	Permissions []string `json:"permissions"`
}

type LoginUserHandler struct {
	pool           *pgxpool.Pool
	passwordHasher *auth.Argon2idPasswordHasher
	jwtProvider    *auth.JWTManager
}

func NewLoginUserHandler(pool *pgxpool.Pool, passwordHasher *auth.Argon2idPasswordHasher, jwtProvider *auth.JWTManager) *LoginUserHandler {
	return &LoginUserHandler{
		pool:           pool,
		passwordHasher: passwordHasher,
		jwtProvider:    jwtProvider,
	}
}

func (h *LoginUserHandler) Handle(ctx context.Context, cmd LoginUserCommand) (domain.Result[AuthTokenResponse], error) {
	v := domain.NewValidator()
	v.NotEmpty("Email", cmd.Email).MaxLength("Email", cmd.Email, 256).Format("Email", validateEmailBasic(cmd.Email))
	v.NotEmpty("Password", cmd.Password).MaxLength("Password", cmd.Password, 128)
	if verr, failed := v.Err(); failed {
		return domain.Failure[AuthTokenResponse](verr), nil
	}

	normalizedEmail := strings.ToLower(strings.TrimSpace(cmd.Email))
	var userID uuid.UUID
	var identityID string
	var passwordHash *string
	err := h.pool.QueryRow(ctx, "SELECT id, identity_id, password_hash FROM users.users WHERE email = $1", normalizedEmail).Scan(&userID, &identityID, &passwordHash)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return domain.Result[AuthTokenResponse]{}, err
	}
	const dummyArgon2idHash = "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY"
	if passwordHash == nil || *passwordHash == "" {
		if _, err := h.passwordHasher.Verify(ctx, cmd.Password, dummyArgon2idHash); err != nil {
			return domain.Result[AuthTokenResponse]{}, err
		}
		return domain.Failure[AuthTokenResponse](usersdomain.ErrInvalidCredentials), nil
	}
	verified, err := h.passwordHasher.Verify(ctx, cmd.Password, *passwordHash)
	if err != nil {
		return domain.Result[AuthTokenResponse]{}, err
	}
	if !verified {
		return domain.Failure[AuthTokenResponse](usersdomain.ErrInvalidCredentials), nil
	}
	// Verification can take long enough for access to change. Read the profile, roles and grants
	// in one snapshot, including active accounts without any grants.
	const profileSQL = `
		SELECT u.email, u.first_name, u.last_name,
		       ARRAY(SELECT r.role_name FROM users.user_roles r WHERE r.user_id = u.id ORDER BY r.role_name),
		       ARRAY(SELECT DISTINCT p.permission_code FROM users.user_roles r
		             JOIN users.role_permissions p ON p.role_name = r.role_name
		             WHERE r.user_id = u.id ORDER BY p.permission_code)
		FROM users.users u
		WHERE u.id = $1 AND u.identity_id = $2 AND u.is_active`
	var profile AuthTokenResponse
	var roles []string
	err = h.pool.QueryRow(ctx, profileSQL, userID, identityID).Scan(
		&profile.Email, &profile.FirstName, &profile.LastName, &roles, &profile.Permissions)
	if errors.Is(err, pgx.ErrNoRows) {
		return domain.Failure[AuthTokenResponse](usersdomain.ErrUserDeactivated), nil
	}
	if err != nil {
		return domain.Result[AuthTokenResponse]{}, err
	}
	profile.UserID = userID.String()
	profile.Roles = make([]string, 0, len(roles))
	for _, name := range roles {
		if role, ok := usersdomain.RoleFromName(name); ok {
			profile.Roles = append(profile.Roles, string(role))
		}
	}
	profile.AccessToken, err = h.jwtProvider.CreateToken(userID, identityID, profile.Email, profile.Roles)
	if err != nil {
		return domain.Result[AuthTokenResponse]{}, err
	}
	return domain.Success(profile), nil
}

type loginRequest struct {
	Email    string `json:"email"`
	Password string `json:"password"`
}

func LoginUserEndpoint(h *LoginUserHandler, authMode string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if strings.EqualFold(authMode, "Oidc") {
			web.WriteProblem(w, domain.NewProblem(
				"Users.LocalAuthDisabled",
				"Local password login is disabled when Authentication:Mode is set to 'Oidc'. Obtain a bearer token from your configured Identity Provider.",
			))
			return
		}

		var req loginRequest
		if verr, ok := web.DecodeJSON(r, &req); !ok {
			web.WriteProblem(w, verr)
			return
		}

		res, err := h.Handle(r.Context(), LoginUserCommand(req))
		web.WriteOK(w, res, err)
	}
}
