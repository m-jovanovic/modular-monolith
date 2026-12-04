package outbox

import (
	"context"
	"encoding/json"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
)

func NewDispatchers(svc *invapp.Service) map[string][]infrastructure.DomainEventDispatcher {
	return map[string][]infrastructure.DomainEventDispatcher{
		invdomain.EventTypeOrderStockReserved: {
			{
				HandlerName: "OrderStockReservedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt invdomain.OrderStockReservedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleOrderStockReservedDomainEvent(ctx, evt)
				},
			},
		},
		invdomain.EventTypeOrderStockRejected: {
			{
				HandlerName: "OrderStockRejectedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt invdomain.OrderStockRejectedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleOrderStockRejectedDomainEvent(ctx, evt)
				},
			},
		},
		invdomain.EventTypeLowStockDetected: {
			{
				HandlerName: "LowStockDetectedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt invdomain.LowStockDetectedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleLowStockDetectedDomainEvent(ctx, evt)
				},
			},
		},
	}
}
