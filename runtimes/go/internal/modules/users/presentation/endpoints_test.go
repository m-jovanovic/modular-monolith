package presentation_test

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	usersapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
	userspres "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/presentation"
)

type failingUsersStore struct{ err error }

func (f failingUsersStore) ExistsByEmail(context.Context, string) (bool, error) { return false, f.err }
func (f failingUsersStore) GetByID(context.Context, uuid.UUID) (*usersdomain.User, error) {
	return nil, f.err
}
func (f failingUsersStore) GetByEmail(context.Context, string) (*usersdomain.User, error) {
	return nil, f.err
}
func (f failingUsersStore) GetByIdentityID(context.Context, string) (*usersdomain.User, error) {
	return nil, f.err
}
func (f failingUsersStore) InsertUser(context.Context, *usersdomain.User) error { return f.err }
func (f failingUsersStore) SaveUser(context.Context, *usersdomain.User) error   { return f.err }
func (f failingUsersStore) QueryUserByID(context.Context, uuid.UUID) (*usersapp.UserResponse, error) {
	return nil, f.err
}
func (f failingUsersStore) QueryAllUsers(context.Context) ([]usersapp.UserResponse, error) {
	return nil, f.err
}
func (f failingUsersStore) QueryUserPermissions(context.Context, string) (application.UserPermissions, bool, error) {
	return application.UserPermissions{}, false, f.err
}

type noopHasher struct{}

func (noopHasher) Hash(string) (string, error) { return "h", nil }
func (noopHasher) Verify(string, string) bool  { return true }

type noopJWT struct{}

func (noopJWT) CreateToken(uuid.UUID, string, string, []string) (string, error) { return "t", nil }

type noopClock struct{}

func (noopClock) NowUTC() time.Time { return time.Now().UTC() }

type noopCache struct{}

func (noopCache) Get(string) (any, bool)          { return nil, false }
func (noopCache) Set(string, any, time.Duration)  {}
func (noopCache) Remove(string)                   {}

type noopBus struct{}

func (noopBus) Publish(context.Context, application.IntegrationEvent) error { return nil }

type allowAllVerifier struct{ uid uuid.UUID }

func (v allowAllVerifier) VerifyToken(string) (application.TokenClaims, error) {
	return application.TokenClaims{Subject: v.uid.String(), IdentityID: v.uid.String(), Email: "a@orbit.io"}, nil
}

type allowAllPerms struct{ uid uuid.UUID }

func (p allowAllPerms) GetUserPermissions(context.Context, string) (domain.Result[application.UserPermissions], error) {
	return domain.Success(application.UserPermissions{
		UserID:      p.uid,
		Permissions: map[string]struct{}{"users:read": {}, "users:modify": {}},
	}), nil
}
func (p allowAllPerms) GetOrProvisionExternalUser(context.Context, application.ExternalIdentity) (domain.Result[application.UserPermissions], error) {
	return p.GetUserPermissions(context.Background(), "")
}

func TestUsersEndpointsUnexpectedErrorPaths(t *testing.T) {
	uid := uuid.New()
	svc := usersapp.NewService(failingUsersStore{err: errors.New("boom")}, noopHasher{}, noopJWT{}, noopClock{}, noopCache{}, noopBus{})
	guard := presentation.NewGuard(allowAllVerifier{uid}, allowAllPerms{uid}, noopCache{}, false)
	ep := userspres.NewEndpoints(svc, guard, "LocalJwt")
	mux := http.NewServeMux()
	ep.MapRoutes(mux)

	reqs := []struct {
		method, path, body string
	}{
		{http.MethodPost, "/api/users/register", `{"email":"a@orbit.io","password":"Password!1","firstName":"A","lastName":"B"}`},
		{http.MethodPost, "/api/users/login", `{"email":"a@orbit.io","password":"Password!1"}`},
		{http.MethodGet, "/api/users/me", ""},
		{http.MethodGet, "/api/users", ""},
		{http.MethodPut, "/api/users/me/profile", `{"firstName":"A","lastName":"B"}`},
		{http.MethodPut, "/api/users/" + uid.String() + "/role", `{"roleName":"Admin"}`},
	}

	for _, tc := range reqs {
		req := httptest.NewRequest(tc.method, tc.path, strings.NewReader(tc.body))
		req.Header.Set("Authorization", "Bearer ok")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		if w.Code != http.StatusInternalServerError {
			t.Fatalf("%s %s expected 500, got %d", tc.method, tc.path, w.Code)
		}
	}

	// QueryUserByID returns nil (not found) -> 404 on /me
	svcNF := usersapp.NewService(failingUsersStore{err: nil}, noopHasher{}, noopJWT{}, noopClock{}, noopCache{}, noopBus{})
	epNF := userspres.NewEndpoints(svcNF, guard, "LocalJwt")
	muxNF := http.NewServeMux()
	epNF.MapRoutes(muxNF)
	req := httptest.NewRequest(http.MethodGet, "/api/users/me", nil)
	req.Header.Set("Authorization", "Bearer ok")
	w := httptest.NewRecorder()
	muxNF.ServeHTTP(w, req)
	if w.Code != http.StatusNotFound {
		t.Fatalf("expected 404 on missing user /me, got %d", w.Code)
	}
}
