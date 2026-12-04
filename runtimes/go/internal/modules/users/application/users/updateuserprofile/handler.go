package updateuserprofile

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

func (h *Handler) Handle(ctx context.Context, cmd Command) (domain.Result[struct{}], error) {
	var verrs []domain.Error
	if cmd.UserID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("UserId.Invalid", "UserId is required."))
	}
	if strings.TrimSpace(cmd.FirstName) == "" || len(strings.TrimSpace(cmd.FirstName)) > 100 {
		verrs = append(verrs, domain.NewValidationFieldError("FirstName.Invalid", "FirstName is required and must not exceed 100 characters."))
	}
	if strings.TrimSpace(cmd.LastName) == "" || len(strings.TrimSpace(cmd.LastName)) > 100 {
		verrs = append(verrs, domain.NewValidationFieldError("LastName.Invalid", "LastName is required and must not exceed 100 characters."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	user, err := h.store.GetByID(ctx, cmd.UserID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if user == nil {
		return domain.FailureUnit(usersdomain.ErrUserNotFound(cmd.UserID)), nil
	}

	res := user.UpdateProfile(cmd.FirstName, cmd.LastName, h.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := h.store.SaveUser(ctx, user); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}
