package outbox

import (
	"context"
	"encoding/json"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	usersapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

func NewDispatchers(svc *usersapp.Service) map[string][]infrastructure.DomainEventDispatcher {
	return map[string][]infrastructure.DomainEventDispatcher{
		usersdomain.EventTypeUserRegistered: {
			{
				HandlerName: "UserRegisteredDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt usersdomain.UserRegisteredDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleUserRegisteredDomainEvent(ctx, evt)
				},
			},
		},
		usersdomain.EventTypeUserProfileUpdated: {
			{
				HandlerName: "UserProfileUpdatedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt usersdomain.UserProfileUpdatedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleUserProfileUpdatedDomainEvent(ctx, evt)
				},
			},
		},
	}
}
