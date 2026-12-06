package orders_test

import (
	"context"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	catcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders"
)

type fixedClock struct{}

func (fixedClock) NowUTC() time.Time { return time.Now().UTC() }

type noopBus struct{}

func (noopBus) Publish(context.Context, application.IntegrationEvent) error { return nil }

type allowVerifier struct{ uid uuid.UUID }

func (v allowVerifier) VerifyToken(string) (application.TokenClaims, error) {
	return application.TokenClaims{Subject: v.uid.String(), IdentityID: v.uid.String()}, nil
}

type allowPermissions struct{ uid uuid.UUID }

func (p allowPermissions) GetUserPermissions(context.Context, string) (domain.Result[application.UserPermissions], error) {
	return domain.Success(application.UserPermissions{UserID: p.uid, Permissions: map[string]struct{}{"orders:read": {}, "orders:create": {}, "orders:manage": {}}}), nil
}

func (p allowPermissions) GetOrProvisionExternalUser(ctx context.Context, _ application.ExternalIdentity) (domain.Result[application.UserPermissions], error) {
	return p.GetUserPermissions(ctx, "")
}

// closedPool returns a pool whose every query fails, to drive the unexpected-error branches.
func closedPool(t *testing.T) *pgxpool.Pool {
	t.Helper()
	pool, err := pgxpool.New(context.Background(), "postgres://modular_monolith:modular_monolith@127.0.0.1:1/modular_monolith")
	if err != nil {
		t.Fatal(err)
	}
	pool.Close()
	return pool
}

type route struct{ method, path, body string }

func expectStatus(t *testing.T, mux *http.ServeMux, status int, routes []route) {
	t.Helper()
	for _, r := range routes {
		req := httptest.NewRequest(r.method, r.path, strings.NewReader(r.body))
		req.Header.Set("Authorization", "Bearer ok")
		req.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		if w.Code != status {
			t.Errorf("%s %s: expected %d, got %d (%s)", r.method, r.path, status, w.Code, w.Body.String())
		}
	}
}

func newGuard(uid uuid.UUID) *presentation.Guard {
	return presentation.NewGuard(allowVerifier{uid}, allowPermissions{uid}, application.NewCache(), false)
}

type noCatalog struct{}

func (noCatalog) GetActiveProductsByIDs(context.Context, []uuid.UUID) (map[uuid.UUID]catcontracts.ProductSnapshot, error) {
	return map[uuid.UUID]catcontracts.ProductSnapshot{}, nil
}

func TestOrdersEndpointsReturn500WhenTheDatabaseFails(t *testing.T) {
	uid := uuid.New()
	mod := orders.New(closedPool(t), noCatalog{}, fixedClock{}, noopBus{}, eventbus.NewRegistry(), nil)
	mux := http.NewServeMux()
	mod.MapEndpoints(mux, newGuard(uid))
	id := uid.String()
	order := `{"shippingStreet":"1 Main","shippingCity":"Oslo","shippingCountry":"NO","shippingPostalCode":"0150","items":[{"productId":"` + id + `","quantity":1}]}`
	expectStatus(t, mux, http.StatusInternalServerError, []route{
		{http.MethodPost, "/api/orders", order},
		{http.MethodGet, "/api/orders", ""},
		{http.MethodGet, "/api/orders?mineOnly=true&page=2&pageSize=500&status=Confirmed", ""},
		{http.MethodGet, "/api/orders/overview", ""},
		{http.MethodGet, "/api/orders/" + id, ""},
		{http.MethodPost, "/api/orders/" + id + "/cancel", `{"reason":"changed my mind"}`},
	})
	expectStatus(t, mux, http.StatusBadRequest, []route{
		{http.MethodPost, "/api/orders", `{"items":[]}`},
		{http.MethodPost, "/api/orders", `{bad`},
		{http.MethodPost, "/api/orders/" + id + "/cancel", `{"reason":"` + strings.Repeat("x", 501) + `"}`},
	})
}

// With a real, empty database every lookup misses: commands answer 404 and lists answer 200.
func TestOrdersEndpointsAgainstAnEmptyDatabase(t *testing.T) {
	url := os.Getenv("APP_TEST_DATABASE_URL")
	if url == "" {
		t.Skip("APP_TEST_DATABASE_URL not set")
	}
	ctx := context.Background()
	pool := isolatedDatabase(t, url)
	if err := orders.Migrate(ctx, pool); err != nil {
		t.Fatal(err)
	}
	uid := uuid.New()
	mod := orders.New(pool, noCatalog{}, fixedClock{}, noopBus{}, eventbus.NewRegistry(), nil)
	mux := http.NewServeMux()
	mod.MapEndpoints(mux, newGuard(uid))
	id := uuid.New().String()
	expectStatus(t, mux, http.StatusNotFound, []route{
		{http.MethodGet, "/api/orders/" + id, ""},
		{http.MethodPost, "/api/orders/" + id + "/cancel", ""},
	})
	expectStatus(t, mux, http.StatusOK, []route{
		{http.MethodGet, "/api/orders/overview", ""},
	})
}

// isolatedDatabase creates a throwaway database so this test never races the
// integration tests that reset the shared database's schemas.
func isolatedDatabase(t *testing.T, url string) *pgxpool.Pool {
	t.Helper()
	ctx := context.Background()
	admin, err := pgxpool.New(ctx, url)
	if err != nil {
		t.Fatal(err)
	}
	name := "modular_monolith_orders_" + strings.ReplaceAll(uuid.NewString(), "-", "")
	if _, err := admin.Exec(ctx, "CREATE DATABASE "+name); err != nil {
		t.Fatal(err)
	}
	cfg, err := pgxpool.ParseConfig(url)
	if err != nil {
		t.Fatal(err)
	}
	cfg.ConnConfig.Database = name
	pool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		pool.Close()
		_, _ = admin.Exec(ctx, "DROP DATABASE IF EXISTS "+name+" WITH (FORCE)")
		admin.Close()
	})
	return pool
}
