package outbox

import (
	"context"
	"encoding/json"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	ordapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
)

func NewDispatchers(svc *ordapp.Service) map[string][]infrastructure.DomainEventDispatcher {
	return map[string][]infrastructure.DomainEventDispatcher{
		orddomain.EventTypeOrderPlaced: {
			{
				HandlerName: "OrderPlacedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt orddomain.OrderPlacedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleOrderPlacedDomainEvent(ctx, evt)
				},
			},
		},
		orddomain.EventTypeOrderCancelled: {
			{
				HandlerName: "OrderCancelledDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt orddomain.OrderCancelledDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleOrderCancelledDomainEvent(ctx, evt)
				},
			},
		},
	}
}
