package features

import (
	"context"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/database"
	userscontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/contracts"
)

type UpdateCustomerProfileCommand struct {
	UserID    uuid.UUID
	FirstName string
	LastName  string
}

type UpdateCustomerProfileHandler struct {
	db *database.DB
}

func NewUpdateCustomerProfileHandler(db *database.DB) *UpdateCustomerProfileHandler {
	return &UpdateCustomerProfileHandler{db: db}
}

func (h *UpdateCustomerProfileHandler) Handle(ctx context.Context, cmd UpdateCustomerProfileCommand) error {
	existing, err := h.db.GetCustomer(ctx, cmd.UserID)
	if err != nil || existing == nil {
		return err
	}
	existing.UpdateName(cmd.FirstName, cmd.LastName)
	return h.db.UpsertCustomer(ctx, existing)
}

type UserProfileUpdatedIntegrationEventHandler struct {
	handler *UpdateCustomerProfileHandler
}

func NewUserProfileUpdatedIntegrationEventHandler(handler *UpdateCustomerProfileHandler) *UserProfileUpdatedIntegrationEventHandler {
	return &UserProfileUpdatedIntegrationEventHandler{handler: handler}
}

func (h *UserProfileUpdatedIntegrationEventHandler) Handle(ctx context.Context, _ pgx.Tx, evt userscontracts.UserProfileUpdatedIntegrationEvent) error {
	return h.handler.Handle(ctx, UpdateCustomerProfileCommand{
		UserID:    evt.UserID,
		FirstName: evt.FirstName,
		LastName:  evt.LastName,
	})
}
