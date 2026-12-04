package registeruser

import (
	"context"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/abstractions"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

type Handler struct {
	store          abstractions.Store
	passwordHasher abstractions.PasswordHasher
	clock          application.Clock
}

func NewHandler(store abstractions.Store, passwordHasher abstractions.PasswordHasher, clock application.Clock) *Handler {
	return &Handler{
		store:          store,
		passwordHasher: passwordHasher,
		clock:          clock,
	}
}

func (h *Handler) Handle(ctx context.Context, cmd Command) (domain.Result[uuid.UUID], error) {
	var verrs []domain.Error
	if !abstractions.ValidateEmailBasic(cmd.Email) || len(strings.TrimSpace(cmd.Email)) > 256 {
		verrs = append(verrs, domain.NewValidationFieldError("Email.Invalid", "A valid email address up to 256 characters is required."))
	}
	if len(cmd.Password) < 8 || len(cmd.Password) > 128 {
		verrs = append(verrs, domain.NewValidationFieldError("Password.Invalid", "Password must be between 8 and 128 characters."))
	}
	if strings.TrimSpace(cmd.FirstName) == "" || len(strings.TrimSpace(cmd.FirstName)) > 100 {
		verrs = append(verrs, domain.NewValidationFieldError("FirstName.Invalid", "First name is required and must not exceed 100 characters."))
	}
	if strings.TrimSpace(cmd.LastName) == "" || len(strings.TrimSpace(cmd.LastName)) > 100 {
		verrs = append(verrs, domain.NewValidationFieldError("LastName.Invalid", "Last name is required and must not exceed 100 characters."))
	}
	if len(verrs) > 0 {
		return domain.Failure[uuid.UUID](domain.NewValidation(verrs...)), nil
	}

	normalizedEmail := strings.ToLower(strings.TrimSpace(cmd.Email))
	exists, err := h.store.ExistsByEmail(ctx, normalizedEmail)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	if exists {
		return domain.Failure[uuid.UUID](usersdomain.ErrEmailAlreadyInUse), nil
	}

	targetRole := usersdomain.RoleCustomer
	if strings.TrimSpace(cmd.RoleName) != "" {
		r, ok := usersdomain.RoleFromName(cmd.RoleName)
		if !ok {
			return domain.Failure[uuid.UUID](usersdomain.ErrInvalidRole(cmd.RoleName)), nil
		}
		targetRole = r
	}

	hash, err := h.passwordHasher.Hash(cmd.Password)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}

	created := usersdomain.CreateUser(normalizedEmail, cmd.FirstName, cmd.LastName, hash, targetRole, h.clock.NowUTC())
	if created.IsFailure() {
		return domain.Failure[uuid.UUID](created.Error()), nil
	}

	if err := h.store.InsertUser(ctx, created.Value()); err != nil {
		return domain.Result[uuid.UUID]{}, err
	}

	return domain.Success(created.Value().ID), nil
}
