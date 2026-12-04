package loginuser

import (
	"context"
	"sort"
	"strings"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/abstractions"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

type Handler struct {
	store          abstractions.Store
	passwordHasher abstractions.PasswordHasher
	jwtProvider    abstractions.JWTProvider
}

func NewHandler(store abstractions.Store, passwordHasher abstractions.PasswordHasher, jwtProvider abstractions.JWTProvider) *Handler {
	return &Handler{
		store:          store,
		passwordHasher: passwordHasher,
		jwtProvider:    jwtProvider,
	}
}

func (h *Handler) Handle(ctx context.Context, cmd Command) (domain.Result[AuthTokenResponse], error) {
	var verrs []domain.Error
	if !abstractions.ValidateEmailBasic(cmd.Email) {
		verrs = append(verrs, domain.NewValidationFieldError("Email.Invalid", "A valid email address is required."))
	}
	if cmd.Password == "" {
		verrs = append(verrs, domain.NewValidationFieldError("Password.Required", "Password is required."))
	}
	if len(verrs) > 0 {
		return domain.Failure[AuthTokenResponse](domain.NewValidation(verrs...)), nil
	}

	normalizedEmail := strings.ToLower(strings.TrimSpace(cmd.Email))
	user, err := h.store.GetByEmail(ctx, normalizedEmail)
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
			if saveErr := h.store.SaveUser(ctx, user); saveErr != nil {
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

	permsRes, found, err := h.store.QueryUserPermissions(ctx, user.IdentityID)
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
