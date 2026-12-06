package features

import (
	"context"
	"net/http"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/database"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

type UpdateUserProfileCommand struct {
	UserID    uuid.UUID
	FirstName string
	LastName  string
}

type UpdateUserProfileHandler struct {
	db    *database.DB
	clock common.Clock
}

func NewUpdateUserProfileHandler(db *database.DB, clock common.Clock) *UpdateUserProfileHandler {
	return &UpdateUserProfileHandler{db: db, clock: clock}
}

func (h *UpdateUserProfileHandler) Handle(ctx context.Context, cmd UpdateUserProfileCommand) (domain.Result[struct{}], error) {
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

	user, err := h.db.GetByID(ctx, cmd.UserID)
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
	if err := h.db.SaveUser(ctx, user); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

type UserProfileUpdatedDomainEventHandler struct {
	eventBus eventbus.Bus
}

func NewUserProfileUpdatedDomainEventHandler(eventBus eventbus.Bus) *UserProfileUpdatedDomainEventHandler {
	return &UserProfileUpdatedDomainEventHandler{eventBus: eventBus}
}

func (h *UserProfileUpdatedDomainEventHandler) Handle(ctx context.Context, evt usersdomain.UserProfileUpdatedDomainEvent) error {
	return h.eventBus.Publish(ctx, contracts.UserProfileUpdatedIntegrationEvent{
		ID:            evt.ID,
		OccurredAtUTC: evt.OccurredAtUTC,
		UserID:        evt.UserID,
		FirstName:     evt.FirstName,
		LastName:      evt.LastName,
	})
}

type updateProfileRequest struct {
	FirstName string `json:"firstName"`
	LastName  string `json:"lastName"`
}

func UpdateUserProfileEndpoint(h *UpdateUserProfileHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		principal, ok := auth.PrincipalFromContext(r.Context())
		if !ok {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}

		var req updateProfileRequest
		if verr, ok := web.DecodeJSON(r, &req); !ok {
			web.WriteProblem(w, verr)
			return
		}

		res, err := h.Handle(r.Context(), UpdateUserProfileCommand{
			UserID:    principal.UserID,
			FirstName: req.FirstName,
			LastName:  req.LastName,
		})
		if err != nil {
			web.WriteUnexpectedError(w, err)
			return
		}
		if res.IsFailure() {
			web.WriteProblem(w, res.Error())
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}
}
