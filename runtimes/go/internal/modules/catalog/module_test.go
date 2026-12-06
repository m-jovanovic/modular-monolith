package catalog_test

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
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog"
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
	return domain.Success(application.UserPermissions{UserID: p.uid, Permissions: map[string]struct{}{"catalog:modify": {}}}), nil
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

func TestCatalogEndpointsReturn500WhenTheDatabaseFails(t *testing.T) {
	uid := uuid.New()
	mod := catalog.New(closedPool(t), fixedClock{}, noopBus{}, nil)
	mux := http.NewServeMux()
	mod.MapEndpoints(mux, newGuard(uid))
	id := uid.String()
	product := `{"categoryId":"` + id + `","sku":"SKU-1","name":"Widget","description":"d","unitPrice":10,"currency":"USD","weightGrams":100,"initialStockQuantity":1,"reorderThreshold":1}`
	expectStatus(t, mux, http.StatusInternalServerError, []route{
		{http.MethodGet, "/api/catalog/categories", ""},
		{http.MethodPost, "/api/catalog/categories", `{"slug":"compute","name":"Compute","description":"d"}`},
		{http.MethodGet, "/api/catalog/products?search=x&status=Active&categoryId=" + id, ""},
		{http.MethodGet, "/api/catalog/products/" + id, ""},
		{http.MethodPost, "/api/catalog/products", product},
		{http.MethodPost, "/api/catalog/products/" + id + "/publish", ""},
		{http.MethodPut, "/api/catalog/products/" + id, `{"name":"Widget","description":"d","weightGrams":100}`},
		{http.MethodPut, "/api/catalog/products/" + id + "/price", `{"unitPrice":12}`},
		{http.MethodPost, "/api/catalog/products/" + id + "/discontinue", ""},
	})
	expectStatus(t, mux, http.StatusBadRequest, []route{
		{http.MethodPost, "/api/catalog/categories", `{"slug":"bad slug!","name":""}`},
		{http.MethodPost, "/api/catalog/products", `{"sku":""}`},
		{http.MethodPut, "/api/catalog/products/" + id + "/price", `{"unitPrice":-1}`},
	})
	if _, err := mod.PublicAPI.GetActiveProductsByIDs(context.Background(), []uuid.UUID{uid}); err == nil {
		t.Error("expected the public API to fail on a closed pool")
	}
	if err := mod.SeedDemoCatalog(context.Background()); err == nil {
		t.Error("expected seeding to fail on a closed pool")
	}
}

// With a real, empty database every lookup misses: commands answer 404 and lists answer 200.
func TestCatalogEndpointsAgainstAnEmptyDatabase(t *testing.T) {
	url := os.Getenv("APP_TEST_DATABASE_URL")
	if url == "" {
		t.Skip("APP_TEST_DATABASE_URL not set")
	}
	ctx := context.Background()
	pool := isolatedDatabase(t, url)
	if err := catalog.Migrate(ctx, pool); err != nil {
		t.Fatal(err)
	}
	uid := uuid.New()
	mod := catalog.New(pool, fixedClock{}, noopBus{}, nil)
	mux := http.NewServeMux()
	mod.MapEndpoints(mux, newGuard(uid))
	id := uuid.New().String()
	expectStatus(t, mux, http.StatusNotFound, []route{
		{http.MethodGet, "/api/catalog/products/" + id, ""},
		{http.MethodPost, "/api/catalog/products/" + id + "/publish", ""},
		{http.MethodPut, "/api/catalog/products/" + id, `{"name":"Widget","description":"d","weightGrams":100}`},
		{http.MethodPut, "/api/catalog/products/" + id + "/price", `{"unitPrice":12}`},
		{http.MethodPost, "/api/catalog/products/" + id + "/discontinue", ""},
	})
	expectStatus(t, mux, http.StatusOK, []route{
		{http.MethodGet, "/api/catalog/categories", ""},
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
	name := "modular_monolith_catalog_" + strings.ReplaceAll(uuid.NewString(), "-", "")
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
