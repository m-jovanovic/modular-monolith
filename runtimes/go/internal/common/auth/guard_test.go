package auth

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

func TestPermissionCacheSweepsExpiredIdentities(t *testing.T) {
	cache := NewCache()
	cache.SetIfCurrent("former", UserPermissions{}, -time.Minute, 0)
	cache.SetIfCurrent("active", UserPermissions{}, time.Minute, 0)
	cache.nextSweep = time.Time{}
	cache.SetIfCurrent("new", UserPermissions{}, time.Minute, 0)
	if _, retained := cache.items["former"]; retained || len(cache.items) != 2 {
		t.Fatalf("expected only current permissions, got %v", cache.items)
	}
}

type stubVerifier struct {
	claims TokenClaims
	err    error
}

func newStubGuard(v stubVerifier, svc PermissionService, cache *Cache, autoProvision bool) *Guard {
	return &Guard{
		verify:            func(string) (TokenClaims, error) { return v.claims, v.err },
		permissionService: svc,
		cache:             cache,
		autoProvisionOIDC: autoProvision,
	}
}

type stubPermSvc struct {
	getRes   domain.Result[UserPermissions]
	getErr   error
	provRes  domain.Result[UserPermissions]
	provErr  error
	provCnt  int
	admin    bool
	adminErr error
}

func (s *stubPermSvc) GetUserPermissions(_ context.Context, _ string) (domain.Result[UserPermissions], error) {
	return s.getRes, s.getErr
}

func (s *stubPermSvc) AdminExists(context.Context) (bool, error) { return s.admin, s.adminErr }

func (s *stubPermSvc) GetOrProvisionExternalUser(_ context.Context, _ ExternalIdentity) (domain.Result[UserPermissions], error) {
	s.provCnt++
	return s.provRes, s.provErr
}

type roleChangeDuringLookup struct {
	stubPermSvc
	cache *Cache
}

func (s *roleChangeDuringLookup) GetUserPermissions(ctx context.Context, identityID string) (domain.Result[UserPermissions], error) {
	result, err := s.stubPermSvc.GetUserPermissions(ctx, identityID)
	// The role change commits after the permissions were read, before the guard can cache them.
	s.cache.Remove("auth:permissions:" + identityID)
	return result, err
}

func TestGuardDoesNotCachePermissionsReadBeforeRoleChange(t *testing.T) {
	cache := NewCache()
	claims := TokenClaims{IdentityID: "changing-role"}
	before := UserPermissions{UserID: uuid.New(), Permissions: map[string]struct{}{"users:modify": {}}}
	service := &roleChangeDuringLookup{stubPermSvc: stubPermSvc{getRes: domain.Success(before)}, cache: cache}
	guard := newStubGuard(stubVerifier{}, service, cache, false)
	if _, ok, err := guard.resolvePermissions(t.Context(), claims); !ok || err != nil {
		t.Fatalf("initial lookup failed: %v", err)
	}
	service.getRes = domain.Success(UserPermissions{UserID: before.UserID})
	perms, ok, err := guard.resolvePermissions(t.Context(), claims)
	_, retained := perms.Permissions["users:modify"]
	if err != nil || !ok || retained {
		t.Fatalf("unexpected permissions after role change: %+v, %v", perms, err)
	}
}

func TestGuardAuthRBACAndOIDCJIT(t *testing.T) {
	uid := uuid.New()
	cache := NewCache()
	perms := UserPermissions{
		UserID:      uid,
		Permissions: map[string]struct{}{"orders:read": {}},
	}

	// Missing Authorization header -> 401
	g := newStubGuard(stubVerifier{}, &stubPermSvc{}, cache, true)
	h := g.RequirePermission("orders:read", func(http.ResponseWriter, *http.Request) {
		t.Fatal("missing authorization must not reach the handler")
	})

	w := httptest.NewRecorder()
	h(w, httptest.NewRequest(http.MethodGet, "/", nil))
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 missing header, got %d", w.Code)
	}

	// Verifier error -> 401
	gErr := newStubGuard(stubVerifier{err: errors.New("bad sig")}, &stubPermSvc{}, cache, true)
	w = httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodGet, "/", nil)
	req.Header.Set("Authorization", "Bearer bad")
	gErr.RequirePermission("orders:read", func(w http.ResponseWriter, _ *http.Request) {})(w, req)
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 invalid token, got %d", w.Code)
	}

	// Permission service infrastructure error -> 500
	g500 := newStubGuard(stubVerifier{claims: TokenClaims{IdentityID: "id-500"}},
		&stubPermSvc{getErr: errors.New("db down")},
		NewCache(),
		true,
	)
	w = httptest.NewRecorder()
	g500.RequirePermission("orders:read", func(w http.ResponseWriter, _ *http.Request) {})(w, req)
	if w.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 on permSvc error, got %d", w.Code)
	}

	noActiveUser := newStubGuard(stubVerifier{claims: TokenClaims{IdentityID: "id-missing"}},
		&stubPermSvc{getRes: domain.Failure[UserPermissions](domain.NewNotFound("NF", "nf"))},
		NewCache(),
		false,
	)
	w = httptest.NewRecorder()
	noActiveUser.RequirePermission("orders:read", func(w http.ResponseWriter, _ *http.Request) {})(w, req)
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 when no active user matches the token, got %d", w.Code)
	}

	// OIDC JIT error -> 500
	gOidcErr := newStubGuard(stubVerifier{claims: TokenClaims{IdentityID: "oidc-err", Email: "e@example.com", IsOIDC: true}},
		&stubPermSvc{
			getRes:  domain.Failure[UserPermissions](domain.NewNotFound("NF", "nf")),
			provErr: errors.New("jit db error"),
		},
		NewCache(),
		true,
	)
	w = httptest.NewRecorder()
	gOidcErr.RequirePermission("orders:read", func(w http.ResponseWriter, _ *http.Request) {})(w, req)
	if w.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 on OIDC JIT error, got %d", w.Code)
	}

	// OIDC JIT success -> 200, then second call hits cache, then insufficient perm -> 403
	permSvc := &stubPermSvc{
		getRes:  domain.Failure[UserPermissions](domain.NewNotFound("NF", "nf")),
		provRes: domain.Success(perms),
	}
	oidcCache := NewCache()
	gOidc := newStubGuard(stubVerifier{claims: TokenClaims{IdentityID: "oidc-1", Email: "oidc@example.com", IsOIDC: true, FirstName: "O", LastName: "U"}},
		permSvc,
		oidcCache,
		true,
	)
	w = httptest.NewRecorder()
	gOidc.RequirePermission("orders:read", func(w http.ResponseWriter, r *http.Request) {
		p, ok := PrincipalFromContext(r.Context())
		if !ok || p.UserID != uid || !p.HasPermission("orders:read") || p.HasPermission("orders:manage") {
			t.Fatal("missing or invalid principal")
		}
		w.WriteHeader(http.StatusOK)
	})(w, req)
	if w.Code != http.StatusOK || permSvc.provCnt != 1 {
		t.Fatalf("expected 200 with 1 JIT provision, got code=%d cnt=%d", w.Code, permSvc.provCnt)
	}

	// Second request hits cache (provCnt stays 1)
	w = httptest.NewRecorder()
	gOidc.RequirePermission("orders:read", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) })(w, req)
	if w.Code != http.StatusOK || permSvc.provCnt != 1 {
		t.Fatalf("expected cached hit, got code=%d cnt=%d", w.Code, permSvc.provCnt)
	}

	// Missing required permission -> 403
	w = httptest.NewRecorder()
	gOidc.RequirePermission("orders:manage", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) })(w, req)
	if w.Code != http.StatusForbidden {
		t.Fatalf("expected 403 missing permission, got %d", w.Code)
	}
}

func TestGuardIdentifyKeepsAPublicEndpointPublic(t *testing.T) {
	known := domain.Success(UserPermissions{UserID: uuid.New(), Permissions: map[string]struct{}{"inventory:modify": {}}})
	for name, c := range map[string]struct {
		header     string
		verifier   stubVerifier
		service    *stubPermSvc
		wantCode   int
		identified bool
	}{
		"no token":      {"", stubVerifier{}, &stubPermSvc{getRes: known}, http.StatusOK, false},
		"invalid token": {"Bearer x", stubVerifier{err: errors.New("expired")}, &stubPermSvc{getRes: known}, http.StatusOK, false},
		"valid token":   {"Bearer x", stubVerifier{claims: TokenClaims{IdentityID: "id"}}, &stubPermSvc{getRes: known}, http.StatusOK, true},
		"failed lookup": {"Bearer x", stubVerifier{claims: TokenClaims{IdentityID: "id"}}, &stubPermSvc{getErr: errors.New("db down")}, http.StatusInternalServerError, false},
	} {
		called, identified := false, false
		handler := newStubGuard(c.verifier, c.service, NewCache(), false).Identify(func(_ http.ResponseWriter, r *http.Request) {
			called = true
			principal, _ := PrincipalFromContext(r.Context())
			identified = principal.HasPermission("inventory:modify")
		})
		req := httptest.NewRequest(http.MethodGet, "/", nil)
		req.Header.Set("Authorization", c.header)
		rec := httptest.NewRecorder()
		handler(rec, req)
		if called != (c.wantCode == http.StatusOK) {
			t.Fatalf("%s: unexpected public handler invocation: called=%v", name, called)
		}
		if rec.Code != c.wantCode || identified != c.identified {
			t.Fatalf("%s: expected %d and identified=%v, got %d and %v", name, c.wantCode, c.identified, rec.Code, identified)
		}
	}
}

func TestGuardFirstAdministratorIsOrdinaryOnceThereIsAnAdministrator(t *testing.T) {
	status := func(svc *stubPermSvc) int {
		claims := TokenClaims{IdentityID: "oidc-1", Email: "owner@example.com", IsOIDC: true, FirstAdmin: true}
		req := httptest.NewRequest(http.MethodGet, "/", nil)
		req.Header.Set("Authorization", "Bearer token")
		w := httptest.NewRecorder()
		newStubGuard(stubVerifier{claims: claims}, svc, NewCache(), false).RequirePermission("", func(http.ResponseWriter, *http.Request) {})(w, req)
		return w.Code
	}
	perms := domain.Success(UserPermissions{UserID: uuid.New()})
	unknown := domain.Failure[UserPermissions](domain.NewNotFound("NF", "nf"))

	for _, tc := range []struct {
		name         string
		svc          *stubPermSvc
		code         int
		provisioning int
	}{
		{"no administrator", &stubPermSvc{getRes: perms, provRes: perms}, http.StatusOK, 1},
		{"known, with an administrator", &stubPermSvc{getRes: perms, admin: true}, http.StatusOK, 0},
		{"unknown, with an administrator", &stubPermSvc{getRes: unknown, admin: true}, http.StatusUnauthorized, 0},
		{"the check fails", &stubPermSvc{getRes: perms, adminErr: errors.New("db")}, http.StatusInternalServerError, 0},
	} {
		if code := status(tc.svc); code != tc.code || tc.svc.provCnt != tc.provisioning {
			t.Fatalf("%s: got %d after %d provisioning calls", tc.name, code, tc.svc.provCnt)
		}
	}
}
