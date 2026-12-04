package main

import (
	"context"
	"errors"
	"log"
	"math"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	catapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application"
	catinfra "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/infrastructure"
	invinfra "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/infrastructure"
	ordinfra "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/infrastructure"
	shpinfra "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/infrastructure"
	usersapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application"
	usersinfra "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/infrastructure"
)

type demoPersona struct {
	Label     string `json:"label"`
	Role      string `json:"role"`
	Email     string `json:"email"`
	Password  string `json:"password"`
	FirstName string `json:"firstName"`
	LastName  string `json:"lastName"`
	Summary   string `json:"summary"`
}

var demoPersonas = []demoPersona{
	{
		Label:     "Platform Admin",
		Role:      "Admin",
		Email:     "admin@orbit.io",
		Password:  "Orbit!Admin123",
		FirstName: "Elena",
		LastName:  "Vance",
		Summary:   "Full access across Users, Catalog, Inventory, Orders, Shipments, and System telemetry.",
	},
	{
		Label:     "Catalog Manager",
		Role:      "CatalogManager",
		Email:     "catalog@orbit.io",
		Password:  "Orbit!Catalog123",
		FirstName: "Marcus",
		LastName:  "Chen",
		Summary:   "Manages categories, SKUs, pricing, and product lifecycle transitions.",
	},
	{
		Label:     "Warehouse Operator",
		Role:      "WarehouseOperator",
		Email:     "warehouse@orbit.io",
		Password:  "Orbit!Warehouse123",
		FirstName: "Sora",
		LastName:  "Takahashi",
		Summary:   "Manages warehouse stock, restocks, picking, packing, carrier dispatch, and delivery.",
	},
	{
		Label:     "B2B Buyer",
		Role:      "Customer",
		Email:     "buyer@orbit.io",
		Password:  "Orbit!Buyer123",
		FirstName: "Liam",
		LastName:  "O'Connor",
		Summary:   "Browses active SKUs, submits purchase orders, and tracks or cancels orders.",
	},
}

type App struct {
	Handler   http.Handler
	Pool      *pgxpool.Pool
	Config    infrastructure.Config
	Clock     infrastructure.SystemClock
	Cache     *infrastructure.InMemoryCache
	Hasher    *infrastructure.Argon2idPasswordHasher
	JWTMgr    *infrastructure.JWTManager
	Tracer    *infrastructure.OTLPTracer
	Registry  *eventbus.TopicSubscriptionRegistry
	Bus       *eventbus.ChannelEventBus
	Guard     *presentation.Guard
	Users     *usersinfra.Module
	Catalog   *catinfra.Module
	Inventory *invinfra.Module
	Orders    *ordinfra.Module
	Shipments *shpinfra.Module
}

func newApp(ctx context.Context, pool *pgxpool.Pool, cfg infrastructure.Config) (*App, error) {
	clock := infrastructure.NewSystemClock()
	cache := infrastructure.NewInMemoryCache()
	hasher := infrastructure.NewArgon2idPasswordHasher()
	jwtMgr := infrastructure.NewJWTManager(cfg)
	tracer := infrastructure.NewOTLPTracer(cfg)
	tracer.Start(ctx)

	registry := eventbus.NewRegistry()
	bus := eventbus.NewChannelEventBus(registry, eventbus.Options{
		ChannelCapacity:     cfg.EventBusChannelCapacity,
		MaxDeliveryAttempts: cfg.EventBusMaxDeliveryAttempts,
		InitialRetryDelayMs: cfg.EventBusInitialRetryDelayMs,
	}, tracer)

	usersMod, guard := usersinfra.NewModule(pool, cfg, hasher, jwtMgr, clock, cache, bus, tracer)
	catMod := catinfra.NewModule(pool, clock, bus, guard, tracer)
	invMod := invinfra.NewModule(pool, clock, bus, registry, guard, tracer)
	ordMod := ordinfra.NewModule(pool, catMod.PublicAPI, clock, bus, registry, guard, tracer)
	shpMod := shpinfra.NewModule(pool, clock, bus, registry, guard, tracer)

	if cfg.ApplyMigrationsOnStartup {
		log.Println("Applying module schema migrations...")
		if err := applyMigrations(ctx, pool); err != nil {
			return nil, err
		}
		log.Println("Verified strict schema-per-module isolation: 0 tables in 'public' schema.")
	}

	// Freeze routing table and start bounded-channel consumers + per-module outbox processors.
	bus.Start(ctx)
	usersMod.Outbox.Start(ctx)
	catMod.Outbox.Start(ctx)
	invMod.Outbox.Start(ctx)
	ordMod.Outbox.Start(ctx)
	shpMod.Outbox.Start(ctx)

	if cfg.SeedDemoData {
		if err := seedDemoWorkspace(ctx, usersMod, catMod, bus); err != nil {
			return nil, err
		}
	}

	mux := http.NewServeMux()
	mapSystemEndpoints(mux, pool, cfg, tracer, bus, guard)
	usersMod.Endpoints.MapRoutes(mux)
	catMod.Endpoints.MapRoutes(mux)
	invMod.Endpoints.MapRoutes(mux)
	ordMod.Endpoints.MapRoutes(mux)
	shpMod.Endpoints.MapRoutes(mux)

	handler := presentation.CORSMiddleware(
		cfg.CorsAllowedOrigins,
		presentation.TraceAndRecoveryMiddleware(tracer, mux),
	)

	return &App{
		Handler:   handler,
		Pool:      pool,
		Config:    cfg,
		Clock:     clock,
		Cache:     cache,
		Hasher:    hasher,
		JWTMgr:    jwtMgr,
		Tracer:    tracer,
		Registry:  registry,
		Bus:       bus,
		Guard:     guard,
		Users:     usersMod,
		Catalog:   catMod,
		Inventory: invMod,
		Orders:    ordMod,
		Shipments: shpMod,
	}, nil
}

func main() {
	cfg, err := infrastructure.LoadConfigFromEnv()
	if err != nil {
		log.Fatalf("configuration error: %v", err)
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	pool, err := connectPoolWithRetry(ctx, cfg.DatabaseURL, 20*time.Second)
	if err != nil {
		log.Fatalf("database connection failed: %v", err)
	}
	defer pool.Close()

	app, err := newApp(ctx, pool, cfg)
	if err != nil {
		log.Fatalf("application startup failed: %v", err)
	}

	srv := &http.Server{
		Addr:              "0.0.0.0:" + cfg.Port,
		Handler:           app.Handler,
		ReadHeaderTimeout: 10 * time.Second,
	}

	go func() {
		<-ctx.Done()
		shutCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutCtx)
	}()

	log.Printf("Orbit Go 1.24 Modular Monolith listening on http://0.0.0.0:%s", cfg.Port)
	if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatalf("http server error: %v", err)
	}
}

func connectPoolWithRetry(ctx context.Context, dbURL string, maxWait time.Duration) (*pgxpool.Pool, error) {
	deadline := time.Now().Add(maxWait)
	var lastErr error
	for {
		pool, err := infrastructure.NewPgPool(ctx, dbURL)
		if err == nil {
			return pool, nil
		}
		lastErr = err
		if time.Now().After(deadline) {
			return nil, lastErr
		}
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-time.After(500 * time.Millisecond):
		}
	}
}

func applyMigrations(ctx context.Context, pool *pgxpool.Pool) error {
	if err := usersinfra.Migrate(ctx, pool); err != nil {
		return err
	}
	if err := catinfra.Migrate(ctx, pool); err != nil {
		return err
	}
	if err := invinfra.Migrate(ctx, pool); err != nil {
		return err
	}
	if err := ordinfra.Migrate(ctx, pool); err != nil {
		return err
	}
	if err := shpinfra.Migrate(ctx, pool); err != nil {
		return err
	}
	return infrastructure.VerifyZeroPublicSchemaTables(ctx, pool)
}

func seedDemoWorkspace(
	ctx context.Context,
	usersMod *usersinfra.Module,
	catMod *catinfra.Module,
	bus *eventbus.ChannelEventBus,
) error {
	for _, p := range demoPersonas {
		_, err := usersMod.Service.RegisterUser(ctx, usersapp.RegisterUserCommand{
			Email:     p.Email,
			Password:  p.Password,
			FirstName: p.FirstName,
			LastName:  p.LastName,
			RoleName:  p.Role,
		})
		if err != nil {
			return err
		}
	}

	catsRes, err := catMod.Service.GetCategories(ctx)
	if err != nil {
		return err
	}
	if catsRes.IsSuccess() && len(catsRes.Value()) == 0 {
		log.Println("Seeding initial Orbit B2B catalog and warehouse stock...")

		computeCat, err := catMod.Service.CreateCategory(ctx, catapp.CreateCategoryCommand{
			Slug:        "compute-nodes",
			Name:        "Compute & Rack Nodes",
			Description: "High-density rack servers and AI inference blade units.",
		})
		if err != nil {
			return err
		}

		networkCat, err := catMod.Service.CreateCategory(ctx, catapp.CreateCategoryCommand{
			Slug:        "optical-networking",
			Name:        "Optical Networking",
			Description: "Top-of-rack switches, transceivers, and low-latency interconnects.",
		})
		if err != nil {
			return err
		}

		edgeCat, err := catMod.Service.CreateCategory(ctx, catapp.CreateCategoryCommand{
			Slug:        "industrial-edge",
			Name:        "Industrial Edge Gateways",
			Description: "Ruggedized telemetry gateways and DIN-rail sensor controllers.",
		})
		if err != nil {
			return err
		}

		if computeCat.IsSuccess() {
			_, _ = catMod.Service.CreateProduct(ctx, catapp.CreateProductCommand{
				CategoryID:           computeCat.Value(),
				SKU:                  "SRV-BLADE-X2",
				Name:                 "Orbit Blade Server X2 (64-Core)",
				Description:          "Dual-socket 2U rackmount compute node with redundant NVMe bays.",
				UnitPrice:            4250.00,
				Currency:             "USD",
				WeightGrams:          14800,
				InitialStockQuantity: 18,
				ReorderThreshold:     5,
				PublishImmediately:   true,
			})
			_, _ = catMod.Service.CreateProduct(ctx, catapp.CreateProductCommand{
				CategoryID:           computeCat.Value(),
				SKU:                  "GPU-MOD-H200",
				Name:                 "Tensor Accelerator Module 141GB",
				Description:          "High-bandwidth PCIe Gen5 inference accelerator card — scarce allocation.",
				UnitPrice:            8900.00,
				Currency:             "USD",
				WeightGrams:          3200,
				InitialStockQuantity: 2,
				ReorderThreshold:     3,
				PublishImmediately:   true,
			})
		}

		if networkCat.IsSuccess() {
			_, _ = catMod.Service.CreateProduct(ctx, catapp.CreateProductCommand{
				CategoryID:           networkCat.Value(),
				SKU:                  "SW-TOR-400G",
				Name:                 "32-Port 400GbE Top-of-Rack Switch",
				Description:          "Non-blocking L2/L3 spine-leaf optical switch with redundant PSUs.",
				UnitPrice:            6100.00,
				Currency:             "USD",
				WeightGrams:          9400,
				InitialStockQuantity: 12,
				ReorderThreshold:     4,
				PublishImmediately:   true,
			})
			_, _ = catMod.Service.CreateProduct(ctx, catapp.CreateProductCommand{
				CategoryID:           networkCat.Value(),
				SKU:                  "OPT-QSFP-DD",
				Name:                 "400G QSFP-DD Optical Transceiver",
				Description:          "Single-mode 2km optical transceiver module for data center fabrics.",
				UnitPrice:            390.00,
				Currency:             "USD",
				WeightGrams:          180,
				InitialStockQuantity: 60,
				ReorderThreshold:     15,
				PublishImmediately:   true,
			})
		}

		if edgeCat.IsSuccess() {
			_, _ = catMod.Service.CreateProduct(ctx, catapp.CreateProductCommand{
				CategoryID:           edgeCat.Value(),
				SKU:                  "EDG-GW-PRO",
				Name:                 "Rugged Industrial Telemetry Gateway",
				Description:          "IP67 fanless edge controller with dual LTE/5G uplink and Modbus/OPC-UA.",
				UnitPrice:            1150.00,
				Currency:             "USD",
				WeightGrams:          2100,
				InitialStockQuantity: 24,
				ReorderThreshold:     6,
				PublishImmediately:   true,
			})
			_, _ = catMod.Service.CreateProduct(ctx, catapp.CreateProductCommand{
				CategoryID:           edgeCat.Value(),
				SKU:                  "EDG-NPU-MINI",
				Name:                 "Compact Vision Edge Unit (Draft)",
				Description:          "Next-generation DIN-rail optical inspection unit awaiting final QA sign-off.",
				UnitPrice:            780.00,
				Currency:             "USD",
				WeightGrams:          950,
				InitialStockQuantity: 15,
				ReorderThreshold:     5,
				PublishImmediately:   false,
			})
		}
	}

	// Converge initial outbox -> eventbus -> inbox projections before opening HTTP traffic.
	_ = usersMod.Outbox.ProcessPending(ctx)
	_ = catMod.Outbox.ProcessPending(ctx)
	bus.WaitForIdle(ctx, 5*time.Second)
	return nil
}

type readinessCheck struct {
	Name       string  `json:"name"`
	Status     string  `json:"status"`
	DurationMs float64 `json:"durationMs"`
	Error      *string `json:"error"`
}

type healthReport struct {
	Status          string           `json:"status"`
	TotalDurationMs float64          `json:"totalDurationMs"`
	Checks          []readinessCheck `json:"checks"`
}

type moduleDescriptor struct {
	ModuleName string `json:"moduleName"`
	SchemaName string `json:"schemaName"`
	DbContext  string `json:"dbContext"`
}

func round2(v float64) float64 {
	return math.Round(v*100) / 100
}

func mapSystemEndpoints(
	mux *http.ServeMux,
	pool *pgxpool.Pool,
	cfg infrastructure.Config,
	tracer *infrastructure.OTLPTracer,
	bus *eventbus.ChannelEventBus,
	guard *presentation.Guard,
) {
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, _ *http.Request) {
		presentation.WriteJSON(w, http.StatusOK, healthReport{
			Status:          "Healthy",
			TotalDurationMs: 0.01,
			Checks:          make([]readinessCheck, 0),
		})
	})

	mux.HandleFunc("GET /ready", func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		schemas := []string{"users", "catalog", "inventory", "orders", "shipments"}
		checks := make([]readinessCheck, 0, len(schemas))
		overall := "Healthy"
		httpStatus := http.StatusOK

		for _, sc := range schemas {
			cStart := time.Now()
			err := infrastructure.CheckSchemaReady(r.Context(), pool, sc)
			dur := round2(float64(time.Since(cStart).Microseconds()) / 1000.0)
			if err != nil {
				overall = "Unhealthy"
				httpStatus = http.StatusServiceUnavailable
				msg := err.Error()
				checks = append(checks, readinessCheck{
					Name:       "schema:" + sc,
					Status:     "Unhealthy",
					DurationMs: dur,
					Error:      &msg,
				})
			} else {
				checks = append(checks, readinessCheck{
					Name:       "schema:" + sc,
					Status:     "Healthy",
					DurationMs: dur,
					Error:      nil,
				})
			}
		}

		totalMs := round2(float64(time.Since(start).Microseconds()) / 1000.0)
		presentation.WriteJSON(w, httpStatus, healthReport{
			Status:          overall,
			TotalDurationMs: totalMs,
			Checks:          checks,
		})
	})

	mux.HandleFunc("GET /api/system/architecture", func(w http.ResponseWriter, _ *http.Request) {
		var oidcAuth *string
		if strings.EqualFold(cfg.AuthMode, "Oidc") && cfg.OidcAuthority != "" {
			a := cfg.OidcAuthority
			oidcAuth = &a
		}

		modules := []moduleDescriptor{
			{ModuleName: "Catalog", SchemaName: "catalog", DbContext: "CatalogPostgresStore"},
			{ModuleName: "Inventory", SchemaName: "inventory", DbContext: "InventoryPostgresStore"},
			{ModuleName: "Orders", SchemaName: "orders", DbContext: "OrdersPostgresStore"},
			{ModuleName: "Shipments", SchemaName: "shipments", DbContext: "ShipmentsPostgresStore"},
			{ModuleName: "Users", SchemaName: "users", DbContext: "UsersPostgresStore"},
		}

		payload := map[string]any{
			"service":            "Orbit Modular Monolith",
			"runtime":            "Go 1.24 (net/http + pgx)",
			"databaseEngine":     "PostgreSQL 18 (Schema-per-Module)",
			"messagingTransport": "Go Bounded Channels (chan) Topic Pub/Sub + Transactional Outbox/Inbox",
			"authentication": map[string]any{
				"mode":               cfg.AuthMode,
				"authorizationModel": "In-App RBAC",
				"oidcAuthority":      oidcAuth,
			},
			"openTelemetry": map[string]any{
				"otlpExporterEnabled": tracer.Enabled(),
				"otlpEndpoint":        tracer.DisplayEndpoint(),
				"signals":             []string{"Traces", "Metrics", "Logs"},
			},
			"modules":  modules,
			"eventBus": bus.GetSnapshot(),
		}
		presentation.WriteJSON(w, http.StatusOK, payload)
	})

	if cfg.SeedDemoData {
		mux.HandleFunc("GET /api/system/demo-personas", func(w http.ResponseWriter, _ *http.Request) {
			presentation.WriteJSON(w, http.StatusOK, demoPersonas)
		})
	}

	mux.HandleFunc("POST /api/system/event-bus/dead-letters/{id}/replay", guard.RequirePermission("system:read", func(w http.ResponseWriter, r *http.Request) {
		id, ok := presentation.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}
		replayed, err := bus.ReplayDeadLetter(r.Context(), id)
		if err != nil {
			presentation.WriteUnexpectedError(w, err)
			return
		}
		if !replayed {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}))

	mux.HandleFunc("GET /openapi/v1.json", func(w http.ResponseWriter, _ *http.Request) {
		presentation.WriteJSON(w, http.StatusOK, buildOpenAPISpec())
	})
}

func buildOpenAPISpec() map[string]any {
	op := func(summary, tag string) map[string]any {
		return map[string]any{
			"summary": summary,
			"tags":    []string{tag},
			"responses": map[string]any{
				"200": map[string]any{"description": "Success"},
			},
		}
	}

	return map[string]any{
		"openapi": "3.0.3",
		"info": map[string]any{
			"title":       "Orbit Modular Monolith API (Go 1.24 Runtime)",
			"version":     "1.0.0",
			"description": "Polyglot Modular Monolith HTTP contract with Schema-per-Module PostgreSQL isolation and Go Bounded Channel Pub/Sub.",
		},
		"paths": map[string]any{
			"/health":                   map[string]any{"get": op("Liveness probe", "System")},
			"/ready":                    map[string]any{"get": op("Readiness probe across 5 PostgreSQL schemas", "System")},
			"/api/system/architecture":  map[string]any{"get": op("Architecture & EventBus telemetry snapshot", "System")},
			"/api/system/demo-personas": map[string]any{"get": op("Seeded RBAC demo personas", "System")},
			"/api/system/event-bus/dead-letters/{id}/replay": map[string]any{"post": op("Replay dead-lettered integration event", "System")},

			"/api/users/register":   map[string]any{"post": op("Register customer account", "Users")},
			"/api/users/login":      map[string]any{"post": op("Authenticate and issue HS512 JWT", "Users")},
			"/api/users/me":         map[string]any{"get": op("Get current user profile", "Users")},
			"/api/users":            map[string]any{"get": op("List all users", "Users")},
			"/api/users/me/profile": map[string]any{"put": op("Update current user profile", "Users")},
			"/api/users/{id}/role":  map[string]any{"put": op("Change user RBAC role", "Users")},

			"/api/catalog/categories": map[string]any{
				"get":  op("List catalog categories", "Catalog"),
				"post": op("Create catalog category", "Catalog"),
			},
			"/api/catalog/products": map[string]any{
				"get":  op("Search paginated catalog products", "Catalog"),
				"post": op("Create catalog SKU", "Catalog"),
			},
			"/api/catalog/products/{id}": map[string]any{
				"get": op("Get product by ID", "Catalog"),
				"put": op("Update product details", "Catalog"),
			},
			"/api/catalog/products/{id}/publish":     map[string]any{"post": op("Publish draft product", "Catalog")},
			"/api/catalog/products/{id}/price":       map[string]any{"put": op("Update product price", "Catalog")},
			"/api/catalog/products/{id}/discontinue": map[string]any{"post": op("Discontinue product", "Catalog")},

			"/api/inventory/stock":                        map[string]any{"get": op("List warehouse stock items", "Inventory")},
			"/api/inventory/stock/{productId}":            map[string]any{"get": op("Get stock item by product ID", "Inventory")},
			"/api/inventory/stock/{productId}/restock":    map[string]any{"post": op("Restock warehouse SKU", "Inventory")},
			"/api/inventory/stock/{productId}/adjust":     map[string]any{"put": op("Adjust stock quantity and reorder threshold", "Inventory")},
			"/api/inventory/purchase-orders":              map[string]any{"get": op("List supplier purchase orders", "Inventory"), "post": op("Open supplier purchase order", "Inventory")},
			"/api/inventory/purchase-orders/{id}/receive": map[string]any{"post": op("Receive supplier delivery", "Inventory")},
			"/api/inventory/purchase-orders/{id}/cancel":  map[string]any{"post": op("Cancel outstanding purchase order quantity", "Inventory")},
			"/api/inventory/movements":                    map[string]any{"get": op("List stock ledger movements", "Inventory")},

			"/api/orders": map[string]any{
				"get":  op("List paginated orders", "Orders"),
				"post": op("Place B2B purchase order", "Orders"),
			},
			"/api/orders/overview":    map[string]any{"get": op("Get orders revenue & status overview", "Orders")},
			"/api/orders/{id}":        map[string]any{"get": op("Get order by ID", "Orders")},
			"/api/orders/{id}/cancel": map[string]any{"post": op("Cancel pending or confirmed order", "Orders")},

			"/api/shipments":                    map[string]any{"get": op("List warehouse shipments", "Shipments")},
			"/api/shipments/{id}":               map[string]any{"get": op("Get shipment by ID", "Shipments")},
			"/api/shipments/{id}/start-picking": map[string]any{"post": op("Transition shipment to Picking", "Shipments")},
			"/api/shipments/{id}/pack":          map[string]any{"post": op("Transition shipment to Packed", "Shipments")},
			"/api/shipments/{id}/dispatch":      map[string]any{"post": op("Dispatch shipment with carrier & tracking", "Shipments")},
			"/api/shipments/{id}/deliver":       map[string]any{"post": op("Confirm shipment delivery", "Shipments")},
		},
	}
}
