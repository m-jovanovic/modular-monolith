package updatecustomerprofile

import (
	"context"

	usersie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/integrationevents"
)

type UserProfileUpdatedIntegrationEventHandler struct {
	handler *Handler
}

func NewUserProfileUpdatedIntegrationEventHandler(handler *Handler) *UserProfileUpdatedIntegrationEventHandler {
	return &UserProfileUpdatedIntegrationEventHandler{handler: handler}
}

func (h *UserProfileUpdatedIntegrationEventHandler) Handle(ctx context.Context, evt usersie.UserProfileUpdatedIntegrationEvent) error {
	return h.handler.Handle(ctx, Command{
		UserID:    evt.UserID,
		FirstName: evt.FirstName,
		LastName:  evt.LastName,
	})
}
