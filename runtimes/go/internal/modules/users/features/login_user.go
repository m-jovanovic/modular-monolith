package features

import (
	"context"
	"net/http"
	"sort"
	"strings"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/database"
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
	db             *database.DB
	pool           *pgxpool.Pool
	passwordHasher *infrastructure.Argon2idPasswordHasher
	jwtProvider    *infrastructure.JWTManager
}

func NewLoginUserHandler(db *database.DB, pool *pgxpool.Pool, passwordHasher *infrastructure.Argon2idPasswordHasher, jwtProvider *infrastructure.JWTManager) *LoginUserHandler {
	return &LoginUserHandler{
		db:             db,
		pool:           pool,
		passwordHasher: passwordHasher,
		jwtProvider:    jwtProvider,
	}
}

func (h *LoginUserHandler) Handle(ctx context.Context, cmd LoginUserCommand) (domain.Result[AuthTokenResponse], error) {
	var verrs []domain.Error
	if !validateEmailBasic(cmd.Email) {
		verrs = append(verrs, domain.NewValidationFieldError("Email.Invalid", "A valid email address is required."))
	}
	if cmd.Password == "" {
		verrs = append(verrs, domain.NewValidationFieldError("Password.Required", "Password is required."))
	}
	if len(verrs) > 0 {
		return domain.Failure[AuthTokenResponse](domain.NewValidation(verrs...)), nil
	}

	normalizedEmail := strings.ToLower(strings.TrimSpace(cmd.Email))
	user, err := h.db.GetByEmail(ctx, normalizedEmail)
	if err != nil {
		return domain.Result[AuthTokenResponse]{}, err
	}
	const dummyArgon2idHash = "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$ZQGE5cINHkJEr8WLJJ+pZuuJIGyZXKzd6vwppSnqIYE"
	if user == nil || user.PasswordHash == nil || *user.PasswordHash == "" {
		_ = h.passwordHasher.Verify(cmd.Password, dummyArgon2idHash)
		return domain.Failure[AuthTokenResponse](usersdomain.ErrInvalidCredentials), nil
	}
	if !h.passwordHasher.Verify(cmd.Password, *user.PasswordHash) {
		return domain.Failure[AuthTokenResponse](usersdomain.ErrInvalidCredentials), nil
	}
	if !user.IsActive {
		return domain.Failure[AuthTokenResponse](usersdomain.ErrUserDeactivated), nil
	}
	if !strings.HasPrefix(*user.PasswordHash, "$argon2id$") {
		if upgraded, hashErr := h.passwordHasher.Hash(cmd.Password); hashErr == nil {
			user.PasswordHash = &upgraded
			if saveErr := h.db.SaveUser(ctx, user); saveErr != nil {
				return domain.Result[AuthTokenResponse]{}, saveErr
			}
		}
	}

	roles := make([]string, 0, len(user.Roles))
	for _, r := range user.Roles {
		roles = append(roles, string(r))
	}
	sort.Strings(roles)

	token, err := h.jwtProvider.CreateToken(user.ID, user.IdentityID, user.Email, roles)
	if err != nil {
		return domain.Result[AuthTokenResponse]{}, err
	}

	permsRes, found, err := queryUserPermissions(ctx, h.pool, user.IdentityID)
	if err != nil {
		return domain.Result[AuthTokenResponse]{}, err
	}
	perms := make([]string, 0)
	if found {
		for p := range permsRes.Permissions {
			perms = append(perms, p)
		}
		sort.Strings(perms)
	}

	return domain.Success(AuthTokenResponse{
		AccessToken: token,
		UserID:      user.ID.String(),
		Email:       user.Email,
		FirstName:   user.FirstName,
		LastName:    user.LastName,
		Roles:       roles,
		Permissions: perms,
	}), nil
}

type loginRequest struct {
	Email    string `json:"email"`
	Password string `json:"password"`
}

func LoginUserEndpoint(h *LoginUserHandler, authMode string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if strings.EqualFold(authMode, "Oidc") {
			presentation.WriteProblem(w, domain.NewProblem(
				"Users.LocalAuthDisabled",
				"Local password login is disabled when Authentication:Mode is set to 'Oidc'. Obtain a bearer token from your configured Identity Provider.",
			))
			return
		}

		var req loginRequest
		if verr, ok := presentation.DecodeJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}

		res, err := h.Handle(r.Context(), LoginUserCommand{
			Email:    req.Email,
			Password: req.Password,
		})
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
