package features

import (
	"context"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/database"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

type ProvisionExternalUserCommand struct {
	IdentityID string
	Email      string
	FirstName  string
	LastName   string
	// FirstAdmin asks for the Admin role, which is granted only while there is no administrator.
	FirstAdmin bool
}

type ProvisionExternalUserHandler struct {
	db    *database.DB
	clock common.Clock
}

func NewProvisionExternalUserHandler(db *database.DB, clock common.Clock) *ProvisionExternalUserHandler {
	return &ProvisionExternalUserHandler{db: db, clock: clock}
}

func (h *ProvisionExternalUserHandler) Handle(ctx context.Context, cmd ProvisionExternalUserCommand) (domain.Result[uuid.UUID], error) {
	identity := strings.TrimSpace(cmd.IdentityID)
	email := strings.ToLower(strings.TrimSpace(cmd.Email))
	v := domain.NewValidator()
	v.NotEmpty("IdentityId", identity).MaxLength("IdentityId", identity, 128)
	v.NotEmpty("Email", email).MaxLength("Email", email, 256)
	v.MaxLength("FirstName", strings.TrimSpace(cmd.FirstName), 100)
	v.MaxLength("LastName", strings.TrimSpace(cmd.LastName), 100)
	if verr, failed := v.Err(); failed {
		return domain.Failure[uuid.UUID](verr), nil
	}

	byIdentity, err := h.db.GetByIdentityID(ctx, identity)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	role := usersdomain.RoleCustomer
	if cmd.FirstAdmin {
		adminExists, err := h.db.AdminExists(ctx)
		if err != nil {
			return domain.Result[uuid.UUID]{}, err
		}
		if !adminExists {
			role = usersdomain.RoleAdmin
		}
	}
	if byIdentity != nil {
		if role == usersdomain.RoleAdmin {
			if _, err := promoteToAdmin(ctx, h.db, byIdentity.ID); err != nil {
				return domain.Result[uuid.UUID]{}, err
			}
		}
		return domain.Success(byIdentity.ID), nil
	}

	created := usersdomain.CreateUserFromExternalIdentity(
		identity,
		email,
		cmd.FirstName,
		cmd.LastName,
		role,
		h.clock.NowUTC(),
	)
	if created.IsFailure() {
		return domain.Failure[uuid.UUID](created.Error()), nil
	}
	if err := h.db.InsertUser(ctx, created.Value()); err != nil {
		// Concurrent first sign-ins can collide on either index. Only the identity can authorize reuse.
		if database.IsDuplicateIdentityID(err) || database.IsDuplicateEmail(err) {
			winner, getErr := h.db.GetByIdentityID(ctx, identity)
			if getErr != nil {
				return domain.Result[uuid.UUID]{}, getErr
			}
			if winner != nil {
				return domain.Success(winner.ID), nil
			}
			if database.IsDuplicateEmail(err) {
				return domain.Failure[uuid.UUID](usersdomain.ErrEmailAlreadyInUse), nil
			}
		}
		return domain.Result[uuid.UUID]{}, err
	}
	return domain.Success(created.Value().ID), nil
}
