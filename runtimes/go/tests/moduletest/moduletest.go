// Package moduletest drives one module's endpoints in a test, without the other modules.
package moduletest

import (
	"context"
	"net/http/httptest"
	"os"
	"strings"
	"testing"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/outbox"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
)

var Outbox = outbox.Options{MaxAttempts: 1}

func NewBus() eventbus.Bus {
	return eventbus.NewInMemoryBus(eventbus.NewSubscriptions(), eventbus.NewDispatcher(eventbus.Options{}, nil), nil)
}

type allowPermissions struct {
	uid         uuid.UUID
	permissions []string
}

func (p allowPermissions) GetUserPermissions(context.Context, string) (domain.Result[auth.UserPermissions], error) {
	permissions := map[string]struct{}{}
	for _, permission := range p.permissions {
		permissions[permission] = struct{}{}
	}
	return domain.Success(auth.UserPermissions{UserID: p.uid, Permissions: permissions}), nil
}

func (allowPermissions) AdminExists(context.Context) (bool, error) { return true, nil }

func (p allowPermissions) GetOrProvisionExternalUser(ctx context.Context, _ auth.ExternalIdentity) (domain.Result[auth.UserPermissions], error) {
	return p.GetUserPermissions(ctx, "")
}

// Server is a router whose requests come from one signed-in user. Map the module's endpoints with Router and Guard.
type Server struct {
	Router *web.Router
	Guard  *auth.Guard
	bearer string
}

func NewServer(t *testing.T, uid uuid.UUID, permissions ...string) *Server {
	t.Helper()
	jwt := auth.NewJWTManager(common.Config{JwtSecretKey: strings.Repeat("k", 64), JwtExpirationInMinutes: 5, JwtIssuer: "test", JwtAudience: "test"})
	token, err := jwt.CreateToken(uid, uid.String(), "tester@example.com", nil)
	if err != nil {
		t.Fatal(err)
	}
	return &Server{web.NewRouter(), auth.NewGuard(jwt, allowPermissions{uid, permissions}, auth.NewCache(), false), token}
}

type Route = struct{ Method, Path, Body string }

func (s *Server) ExpectStatus(t *testing.T, status int, routes []Route) {
	t.Helper()
	for _, r := range routes {
		req := httptest.NewRequest(r.Method, r.Path, strings.NewReader(r.Body))
		req.Header.Set("Authorization", "Bearer "+s.bearer)
		req.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		s.Router.ServeHTTP(w, req)
		if w.Code != status {
			t.Errorf("%s %s: expected %d, got %d (%s)", r.Method, r.Path, status, w.Code, w.Body.String())
		}
	}
}

// ClosedPool returns a pool whose every query fails, to drive the unexpected-error branches.
func ClosedPool(t *testing.T) *pgxpool.Pool {
	t.Helper()
	pool, err := pgxpool.New(context.Background(), "postgres://modular_monolith:modular_monolith@127.0.0.1:1/modular_monolith")
	if err != nil {
		t.Fatal(err)
	}
	pool.Close()
	return pool
}

// IsolatedDatabase creates a throwaway database, so the test never races those that reset the shared database's
// schemas. It skips the test when APP_TEST_DATABASE_URL is not set.
func IsolatedDatabase(t *testing.T, module string) *pgxpool.Pool {
	t.Helper()
	url := os.Getenv("APP_TEST_DATABASE_URL")
	if url == "" {
		t.Skip("APP_TEST_DATABASE_URL not set")
	}
	ctx := context.Background()
	admin, err := pgxpool.New(ctx, url)
	if err != nil {
		t.Fatal(err)
	}
	name := "modular_monolith_" + module + "_" + strings.ReplaceAll(uuid.NewString(), "-", "")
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
