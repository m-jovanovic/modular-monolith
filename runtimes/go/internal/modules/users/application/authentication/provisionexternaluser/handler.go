package provisionexternaluser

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
	store abstractions.Store
	clock application.Clock
}

func NewHandler(store abstractions.Store, clock application.Clock) *Handler {
	return &Handler{store: store, clock: clock}
}

func (h *Handler) Handle(ctx context.Context, cmd Command) (domain.Result[uuid.UUID], error) {
	if strings.TrimSpace(cmd.IdentityID) == "" || len(strings.TrimSpace(cmd.IdentityID)) > 128 {
		return domain.Failure[uuid.UUID](domain.NewValidation(
			domain.NewValidationFieldError("IdentityId.Invalid", "IdentityId is required."),
		)), nil
	}
	if strings.TrimSpace(cmd.Email) == "" || len(strings.TrimSpace(cmd.Email)) > 256 {
		return domain.Failure[uuid.UUID](domain.NewValidation(
			domain.NewValidationFieldError("Email.Invalid", "Email is required."),
		)), nil
	}

	byIdentity, err := h.store.GetByIdentityID(ctx, strings.TrimSpace(cmd.IdentityID))
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	if byIdentity != nil {
		return domain.Success(byIdentity.ID), nil
	}

	normalizedEmail := strings.ToLower(strings.TrimSpace(cmd.Email))
	byEmail, err := h.store.GetByEmail(ctx, normalizedEmail)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	if byEmail != nil {
		byEmail.LinkExternalIdentity(cmd.IdentityID)
		if err := h.store.SaveUser(ctx, byEmail); err != nil {
			return domain.Result[uuid.UUID]{}, err
		}
		return domain.Success(byEmail.ID), nil
	}

	created := usersdomain.CreateUserFromExternalIdentity(
		cmd.IdentityID,
		normalizedEmail,
		cmd.FirstName,
		cmd.LastName,
		usersdomain.RoleCustomer,
		h.clock.NowUTC(),
	)
	if created.IsFailure() {
		return domain.Failure[uuid.UUID](created.Error()), nil
	}
	if err := h.store.InsertUser(ctx, created.Value()); err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	return domain.Success(created.Value().ID), nil
}
