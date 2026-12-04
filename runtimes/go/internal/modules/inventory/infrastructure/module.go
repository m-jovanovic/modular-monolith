package infrastructure

import (
	"context"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/infrastructure/database"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/infrastructure/inbox"
	invrepo "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/infrastructure/inventory"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/infrastructure/outbox"
	invpres "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/presentation"
)

const SchemaName = database.SchemaName

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	return database.Migrate(ctx, pool)
}

type Module struct {
	Service   *invapp.Service
	Endpoints *invpres.Endpoints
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
	store := invrepo.NewStore(pool, signal)
	svc := invapp.NewService(store, clock, eventBus)
	endpoints := invpres.NewEndpoints(svc, guard)
	dispatchers := outbox.NewDispatchers(svc)
	inbox.RegisterConsumers(registry, pool, svc)
	outboxProc := infrastructure.NewOutboxProcessor("Inventory", pool, outbox.Queries, signal, dispatchers, tracer)
	return &Module{
		Service:   svc,
		Endpoints: endpoints,
		Outbox:    outboxProc,
	}
}
