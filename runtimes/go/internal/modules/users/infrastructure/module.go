package infrastructure

import (
	"context"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	usersapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/infrastructure/authorization"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/infrastructure/database"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/infrastructure/outbox"
	usersrepo "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/infrastructure/users"
	userspres "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/presentation"
)

const SchemaName = database.SchemaName

type PermissionServiceAdapter = authorization.PermissionServiceAdapter

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	return database.Migrate(ctx, pool)
}

// Module bundles the wired Users bounded context components.
type Module struct {
	Service           *usersapp.Service
	PermissionService application.PermissionService
	Endpoints         *userspres.Endpoints
	Outbox            *infrastructure.OutboxProcessor
}

func NewModule(
	pool *pgxpool.Pool,
	cfg infrastructure.Config,
	hasher usersdomain.PasswordHasher,
	jwtMgr *infrastructure.JWTManager,
	clock application.Clock,
	cache application.Cache,
	eventBus application.EventBus,
	tracer application.SpanRecorder,
) (*Module, *presentation.Guard) {
	signal := infrastructure.NewOutboxSignal()
	store := usersrepo.NewStore(pool, signal)
	svc := usersapp.NewService(store, hasher, jwtMgr, clock, cache, eventBus)
	permSvc := authorization.NewPermissionServiceAdapter(svc)
	guard := presentation.NewGuard(jwtMgr, permSvc, cache, cfg.OidcAutoProvisionUsers)
	endpoints := userspres.NewEndpoints(svc, guard, cfg.AuthMode)
	dispatchers := outbox.NewDispatchers(svc)
	outboxProc := infrastructure.NewOutboxProcessor("Users", pool, outbox.Queries, signal, dispatchers, tracer)
	return &Module{
		Service:           svc,
		PermissionService: permSvc,
		Endpoints:         endpoints,
		Outbox:            outboxProc,
	}, guard
}
