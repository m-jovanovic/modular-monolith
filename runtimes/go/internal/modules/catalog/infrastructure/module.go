package infrastructure

import (
	"context"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	catapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application"
	catrepo "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/infrastructure/catalog"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/infrastructure/database"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/infrastructure/outbox"
	catpres "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/publicapi"
)

const SchemaName = database.SchemaName

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	return database.Migrate(ctx, pool)
}

type Module struct {
	Service   *catapp.Service
	PublicAPI publicapi.CatalogPublicAPI
	Endpoints *catpres.Endpoints
	Outbox    *infrastructure.OutboxProcessor
}

func NewModule(
	pool *pgxpool.Pool,
	clock application.Clock,
	eventBus application.EventBus,
	guard *presentation.Guard,
	tracer application.SpanRecorder,
) *Module {
	signal := infrastructure.NewOutboxSignal()
	store := catrepo.NewStore(pool, signal)
	svc := catapp.NewService(store, clock, eventBus)
	pubAPI := catrepo.NewCatalogPublicAPI(pool)
	endpoints := catpres.NewEndpoints(svc, guard)
	dispatchers := outbox.NewDispatchers(svc)
	outboxProc := infrastructure.NewOutboxProcessor("Catalog", pool, outbox.Queries, signal, dispatchers, tracer)
	return &Module{
		Service:   svc,
		PublicAPI: pubAPI,
		Endpoints: endpoints,
		Outbox:    outboxProc,
	}
}
