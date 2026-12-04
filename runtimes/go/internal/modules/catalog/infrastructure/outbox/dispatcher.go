package outbox

import (
	"context"
	"encoding/json"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	catapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
)

func NewDispatchers(svc *catapp.Service) map[string][]infrastructure.DomainEventDispatcher {
	return map[string][]infrastructure.DomainEventDispatcher{
		catdomain.EventTypeProductPublished: {
			{
				HandlerName: "ProductPublishedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt catdomain.ProductPublishedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleProductPublishedDomainEvent(ctx, evt)
				},
			},
		},
		catdomain.EventTypeProductPriceUpdated: {
			{
				HandlerName: "ProductPriceUpdatedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt catdomain.ProductPriceUpdatedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleProductPriceUpdatedDomainEvent(ctx, evt)
				},
			},
		},
		catdomain.EventTypeProductDiscontinued: {
			{
				HandlerName: "ProductDiscontinuedDomainEventHandler",
				Dispatch: func(ctx context.Context, raw []byte) error {
					var evt catdomain.ProductDiscontinuedDomainEvent
					if err := json.Unmarshal(raw, &evt); err != nil {
						return err
					}
					return svc.HandleProductDiscontinuedDomainEvent(ctx, evt)
				},
			},
		},
	}
}
