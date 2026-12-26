package users_test

import (
	"context"
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/tests/moduletest"
)

func TestUsersEndpointsReturn500WhenTheDatabaseFails(t *testing.T) {
	uid := uuid.New()
	mod := users.New(moduletest.ClosedPool(t), "Local", auth.NewArgon2idPasswordHasher(),
		auth.NewJWTManager(common.Config{JwtSecretKey: strings.Repeat("k", 64), JwtExpirationInMinutes: 5}),
		common.Clock(common.SystemClock), auth.NewCache(), moduletest.NewBus(), nil, moduletest.Outbox)
	srv := moduletest.NewServer(t, uid, "users:read", "users:modify")
	mod.MapEndpoints(srv.Router, srv.Guard, web.NewRateLimiter(1000, time.Minute, nil))
	id := uid.String()
	srv.ExpectStatus(t, http.StatusInternalServerError, []moduletest.Route{
		{http.MethodPost, "/api/users/register", `{"email":"a@b.io","password":"Demo!Pass123","firstName":"A","lastName":"B"}`},
		{http.MethodPost, "/api/users/login", `{"email":"a@b.io","password":"Demo!Pass123"}`},
		{http.MethodGet, "/api/users/me", ""},
		{http.MethodGet, "/api/users", ""},
		{http.MethodPut, "/api/users/me/profile", `{"firstName":"A","lastName":"B"}`},
		{http.MethodPut, "/api/users/" + id + "/role", `{"roleName":"Admin"}`},
	})
	srv.ExpectStatus(t, http.StatusBadRequest, []moduletest.Route{
		{http.MethodPost, "/api/users/register", `{"email":"not-an-email"}`},
		{http.MethodPut, "/api/users/me/profile", `{"firstName":""}`},
	})
	if _, err := mod.PermissionService.GetUserPermissions(context.Background(), "id"); err == nil {
		t.Error("expected permission lookup to fail on a closed pool")
	}
	if _, err := mod.PermissionService.GetOrProvisionExternalUser(context.Background(), auth.ExternalIdentity{IdentityID: "ext", Email: "e@x.io"}); err == nil {
		t.Error("expected provisioning to fail on a closed pool")
	}
	if err := mod.SeedDemoUsers(context.Background(), []users.DemoUser{{Email: "a@b.io", Password: "Demo!Pass123", FirstName: "A", LastName: "B", Role: "Customer"}}); err == nil {
		t.Error("expected seeding to fail on a closed pool")
	}
}

// With a real, empty database every lookup misses: commands answer 404 and lists answer 200.
func TestUsersEndpointsAgainstAnEmptyDatabase(t *testing.T) {
	pool := moduletest.IsolatedDatabase(t, "users")
	if err := users.Migrate(context.Background(), pool); err != nil {
		t.Fatal(err)
	}
	uid := uuid.New()
	mod := users.New(pool, "Local", auth.NewArgon2idPasswordHasher(), auth.NewJWTManager(common.Config{JwtSecretKey: strings.Repeat("k", 64), JwtExpirationInMinutes: 5}), common.Clock(common.SystemClock), auth.NewCache(), moduletest.NewBus(), nil, moduletest.Outbox)
	invalid := users.DemoUser{Email: "invalid@example.com", Password: "tooWeak", FirstName: "Test", LastName: "User", Role: "Customer"}
	if err := mod.SeedDemoUsers(t.Context(), []users.DemoUser{invalid}); err == nil || strings.Contains(err.Error(), invalid.Password) {
		t.Fatalf("invalid demo account must fail without disclosing credentials: %v", err)
	}
	srv := moduletest.NewServer(t, uid, "users:read", "users:modify")
	mod.MapEndpoints(srv.Router, srv.Guard, web.NewRateLimiter(1000, time.Minute, nil))
	id := uuid.New().String()
	srv.ExpectStatus(t, http.StatusNotFound, []moduletest.Route{
		{http.MethodGet, "/api/users/me", ""},
		{http.MethodPut, "/api/users/me/profile", `{"firstName":"A","lastName":"B"}`},
		{http.MethodPut, "/api/users/" + id + "/role", `{"roleName":"Admin"}`},
	})
	srv.ExpectStatus(t, http.StatusOK, []moduletest.Route{
		{http.MethodGet, "/api/users", ""},
	})
}
