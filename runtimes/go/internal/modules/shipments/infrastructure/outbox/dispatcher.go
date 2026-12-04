package outbox

import (
	"context"
	"encoding/json"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	shpapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

func NewDispatchers(svc *shpapp.Service) map[string][]infrastructure.DomainEventDispatcher {
	return map[string][]infrastructure.DomainEventDispatcher{
		shpdomain.EventTypeShipmentDispatched: {
			{
				HandlerName: "ShipmentDispatchedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt shpdomain.ShipmentDispatchedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleShipmentDispatchedDomainEvent(ctx, evt)
				},
			},
		},
		shpdomain.EventTypeShipmentDelivered: {
			{
				HandlerName: "ShipmentDeliveredDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt shpdomain.ShipmentDeliveredDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleShipmentDeliveredDomainEvent(ctx, evt)
				},
			},
		},
	}
}
