package infrastructure

import (
	"context"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	shpapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/infrastructure/database"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/infrastructure/inbox"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/infrastructure/outbox"
	shprepo "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/infrastructure/shipments"
	shppres "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/presentation"
)

const SchemaName = database.SchemaName

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	return database.Migrate(ctx, pool)
}

type Module struct {
	Service   *shpapp.Service
	Endpoints *shppres.Endpoints
	Outbox    *infrastructure.OutboxProcessor
}

func NewModule(
	pool *pgxpool.Pool,
	clock application.Clock,
	eventBus application.EventBus,
	registry *eventbus.TopicSubscriptionRegistry,
	guard *presentation.Guard,
	tracer application.SpanRecorder,
) *Module {
	signal := infrastructure.NewOutboxSignal()
	store := shprepo.NewStore(pool, signal)
	svc := shpapp.NewService(store, clock, eventBus)
	endpoints := shppres.NewEndpoints(svc, guard)
	dispatchers := outbox.NewDispatchers(svc)
	inbox.RegisterConsumers(registry, pool, svc)
	outboxProc := infrastructure.NewOutboxProcessor("Shipments", pool, outbox.Queries, signal, dispatchers, tracer)
	return &Module{
		Service:   svc,
		Endpoints: endpoints,
		Outbox:    outboxProc,
	}
}
