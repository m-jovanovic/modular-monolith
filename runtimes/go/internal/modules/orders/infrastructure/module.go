package infrastructure

import (
	"context"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/publicapi"
	ordapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/infrastructure/database"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/infrastructure/inbox"
	ordrepo "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/infrastructure/orders"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/infrastructure/outbox"
	ordpres "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/presentation"
)

const SchemaName = database.SchemaName

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	return database.Migrate(ctx, pool)
}

type Module struct {
	Service   *ordapp.Service
	Endpoints *ordpres.Endpoints
	Outbox    *infrastructure.OutboxProcessor
}

func NewModule(
	pool *pgxpool.Pool,
	catalogAPI publicapi.CatalogPublicAPI,
	clock application.Clock,
	eventBus application.EventBus,
	registry *eventbus.TopicSubscriptionRegistry,
	guard *presentation.Guard,
	tracer application.SpanRecorder,
) *Module {
	signal := infrastructure.NewOutboxSignal()
	store := ordrepo.NewStore(pool, signal)
	svc := ordapp.NewService(store, catalogAPI, clock, eventBus)
	endpoints := ordpres.NewEndpoints(svc, guard)
	dispatchers := outbox.NewDispatchers(svc)
	inbox.RegisterConsumers(registry, pool, svc)
	outboxProc := infrastructure.NewOutboxProcessor("Orders", pool, outbox.Queries, signal, dispatchers, tracer)
	return &Module{
		Service:   svc,
		Endpoints: endpoints,
		Outbox:    outboxProc,
	}
}
