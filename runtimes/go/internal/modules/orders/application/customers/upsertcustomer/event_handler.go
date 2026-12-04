package upsertcustomer

import (
	"context"

	usersie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/integrationevents"
)

type UserRegisteredIntegrationEventHandler struct {
	handler *Handler
}

func NewUserRegisteredIntegrationEventHandler(handler *Handler) *UserRegisteredIntegrationEventHandler {
	return &UserRegisteredIntegrationEventHandler{handler: handler}
}

func (h *UserRegisteredIntegrationEventHandler) Handle(ctx context.Context, evt usersie.UserRegisteredIntegrationEvent) error {
	return h.handler.Handle(ctx, Command{
		UserID:    evt.UserID,
		Email:     evt.Email,
		FirstName: evt.FirstName,
		LastName:  evt.LastName,
	})
}
