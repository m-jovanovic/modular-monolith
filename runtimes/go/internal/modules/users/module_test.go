package users_test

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
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users"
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
	return domain.Success(application.UserPermissions{UserID: p.uid, Permissions: map[string]struct{}{"users:read": {}, "users:modify": {}}}), nil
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

func TestUsersEndpointsReturn500WhenTheDatabaseFails(t *testing.T) {
	uid := uuid.New()
	mod := users.New(closedPool(t), "Local", infrastructure.NewArgon2idPasswordHasher(),
		infrastructure.NewJWTManager(infrastructure.Config{JwtSecretKey: strings.Repeat("k", 64), JwtExpirationInMinutes: 5}),
		fixedClock{}, application.NewCache(), noopBus{}, nil)
	mux := http.NewServeMux()
	mod.MapEndpoints(mux, newGuard(uid))
	id := uid.String()
	expectStatus(t, mux, http.StatusInternalServerError, []route{
		{http.MethodPost, "/api/users/register", `{"email":"a@b.io","password":"Demo!Pass123","firstName":"A","lastName":"B"}`},
		{http.MethodPost, "/api/users/login", `{"email":"a@b.io","password":"Demo!Pass123"}`},
		{http.MethodGet, "/api/users/me", ""},
		{http.MethodGet, "/api/users", ""},
		{http.MethodPut, "/api/users/me/profile", `{"firstName":"A","lastName":"B"}`},
		{http.MethodPut, "/api/users/" + id + "/role", `{"roleName":"Admin"}`},
	})
	expectStatus(t, mux, http.StatusBadRequest, []route{
		{http.MethodPost, "/api/users/register", `{"email":"not-an-email"}`},
		{http.MethodPut, "/api/users/me/profile", `{"firstName":""}`},
	})
	if _, err := mod.PermissionService.GetUserPermissions(context.Background(), "id"); err == nil {
		t.Error("expected permission lookup to fail on a closed pool")
	}
	if _, err := mod.PermissionService.GetOrProvisionExternalUser(context.Background(), application.ExternalIdentity{IdentityID: "ext", Email: "e@x.io"}); err == nil {
		t.Error("expected provisioning to fail on a closed pool")
	}
	if err := mod.SeedDemoUsers(context.Background(), []users.DemoUser{{Email: "a@b.io", Password: "Demo!Pass123", FirstName: "A", LastName: "B", Role: "Customer"}}); err == nil {
		t.Error("expected seeding to fail on a closed pool")
	}
}

// With a real, empty database every lookup misses: commands answer 404 and lists answer 200.
func TestUsersEndpointsAgainstAnEmptyDatabase(t *testing.T) {
	url := os.Getenv("APP_TEST_DATABASE_URL")
	if url == "" {
		t.Skip("APP_TEST_DATABASE_URL not set")
	}
	ctx := context.Background()
	pool := isolatedDatabase(t, url)
	if err := users.Migrate(ctx, pool); err != nil {
		t.Fatal(err)
	}
	uid := uuid.New()
	mod := users.New(pool, "Local", infrastructure.NewArgon2idPasswordHasher(), infrastructure.NewJWTManager(infrastructure.Config{JwtSecretKey: strings.Repeat("k", 64), JwtExpirationInMinutes: 5}), fixedClock{}, application.NewCache(), noopBus{}, nil)
	mux := http.NewServeMux()
	mod.MapEndpoints(mux, newGuard(uid))
	id := uuid.New().String()
	expectStatus(t, mux, http.StatusNotFound, []route{
		{http.MethodGet, "/api/users/me", ""},
		{http.MethodPut, "/api/users/me/profile", `{"firstName":"A","lastName":"B"}`},
		{http.MethodPut, "/api/users/" + id + "/role", `{"roleName":"Admin"}`},
	})
	expectStatus(t, mux, http.StatusOK, []route{
		{http.MethodGet, "/api/users", ""},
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
	name := "modular_monolith_users_" + strings.ReplaceAll(uuid.NewString(), "-", "")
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
