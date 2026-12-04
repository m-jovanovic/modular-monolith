package registeruser

import (
	"context"
	"fmt"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application/users/getuser"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
	usersie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/integrationevents"
)

type DomainEventHandler struct {
	getUser  *getuser.Handler
	eventBus application.EventBus
}

func NewDomainEventHandler(getUser *getuser.Handler, eventBus application.EventBus) *DomainEventHandler {
	return &DomainEventHandler{getUser: getUser, eventBus: eventBus}
}

func (h *DomainEventHandler) Handle(ctx context.Context, evt usersdomain.UserRegisteredDomainEvent) error {
	userRes, err := h.getUser.Handle(ctx, getuser.Query{UserID: evt.UserID})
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
	return h.eventBus.Publish(ctx, usersie.UserRegisteredIntegrationEvent{
		ID:            evt.ID,
		OccurredAtUTC: evt.OccurredAtUTC,
		UserID:        uid,
		Email:         u.Email,
		FirstName:     u.FirstName,
		LastName:      u.LastName,
	})
}
