package features

import (
	"context"
	"fmt"
	"net/http"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/database"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

type RegisterUserCommand struct {
	Email     string
	Password  string
	FirstName string
	LastName  string
	RoleName  string
}

type RegisterUserHandler struct {
	db             *database.DB
	passwordHasher *infrastructure.Argon2idPasswordHasher
	clock          application.Clock
}

func NewRegisterUserHandler(db *database.DB, passwordHasher *infrastructure.Argon2idPasswordHasher, clock application.Clock) *RegisterUserHandler {
	return &RegisterUserHandler{
		db:             db,
		passwordHasher: passwordHasher,
		clock:          clock,
	}
}

func (h *RegisterUserHandler) Handle(ctx context.Context, cmd RegisterUserCommand) (domain.Result[uuid.UUID], error) {
	var verrs []domain.Error
	if !validateEmailBasic(cmd.Email) || len(strings.TrimSpace(cmd.Email)) > 256 {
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
	exists, err := h.db.ExistsByEmail(ctx, normalizedEmail)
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

	if err := h.db.InsertUser(ctx, created.Value()); err != nil {
		return domain.Result[uuid.UUID]{}, err
	}

	return domain.Success(created.Value().ID), nil
}

type UserRegisteredDomainEventHandler struct {
	getUser  *GetUserHandler
	eventBus application.EventBus
}

func NewUserRegisteredDomainEventHandler(getUser *GetUserHandler, eventBus application.EventBus) *UserRegisteredDomainEventHandler {
	return &UserRegisteredDomainEventHandler{getUser: getUser, eventBus: eventBus}
}

func (h *UserRegisteredDomainEventHandler) Handle(ctx context.Context, evt usersdomain.UserRegisteredDomainEvent) error {
	userRes, err := h.getUser.Handle(ctx, GetUserQuery{UserID: evt.UserID})
	if err != nil {
		return err
	}
	if userRes.IsFailure() {
		return fmt.Errorf("user not found while dispatching UserRegisteredDomainEvent: %s", userRes.Error().Error())
	}
	u := userRes.Value()
	uid, err := uuid.Parse(u.ID)
	if err != nil {
		return err
	}
	return h.eventBus.Publish(ctx, contracts.UserRegisteredIntegrationEvent{
		ID:            evt.ID,
		OccurredAtUTC: evt.OccurredAtUTC,
		UserID:        uid,
		Email:         u.Email,
		FirstName:     u.FirstName,
		LastName:      u.LastName,
	})
}

type registerRequest struct {
	Email     string `json:"email"`
	Password  string `json:"password"`
	FirstName string `json:"firstName"`
	LastName  string `json:"lastName"`
}

func RegisterUserEndpoint(h *RegisterUserHandler, authMode string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if strings.EqualFold(authMode, "Oidc") {
			presentation.WriteProblem(w, domain.NewProblem(
				"Users.LocalAuthDisabled",
				"Local password registration is disabled when Authentication:Mode is set to 'Oidc'. Authenticate via your configured Identity Provider.",
			))
			return
		}

		var req registerRequest
		if verr, ok := presentation.DecodeJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}

		res, err := h.Handle(r.Context(), RegisterUserCommand{
			Email:     req.Email,
			Password:  req.Password,
			FirstName: req.FirstName,
			LastName:  req.LastName,
		})
		if err != nil {
			presentation.WriteUnexpectedError(w, err)
			return
		}
		if res.IsFailure() {
			presentation.WriteProblem(w, res.Error())
			return
		}

		idStr := res.Value().String()
		w.Header().Set("Location", "/api/users/"+idStr)
		presentation.WriteJSON(w, http.StatusCreated, map[string]string{"userId": idStr})
	}
}
