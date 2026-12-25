package auth

import (
	"context"
	"net/http"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
)

// AuthPrincipal holds the authenticated caller's user ID, email, identity ID, and RBAC permissions.
type AuthPrincipal struct {
	UserID      uuid.UUID
	IdentityID  string
	Email       string
	Permissions map[string]struct{}
}

func (p AuthPrincipal) HasPermission(code string) bool {
	_, ok := p.Permissions[code]
	return ok
}

type principalCtxKey struct{}

func PrincipalFromContext(ctx context.Context) (AuthPrincipal, bool) {
	p, ok := ctx.Value(principalCtxKey{}).(AuthPrincipal)
	return p, ok
}

// Guard enforces Bearer authentication and RBAC permission checks for module endpoints.
type Guard struct {
	verify            func(token string) (TokenClaims, error)
	permissionService PermissionService
	cache             *Cache
	autoProvisionOIDC bool
}

func NewGuard(
	verifier *JWTManager,
	permissionService PermissionService,
	cache *Cache,
	autoProvisionOIDC bool,
) *Guard {
	return &Guard{
		verify:            verifier.VerifyToken,
		permissionService: permissionService,
		cache:             cache,
		autoProvisionOIDC: autoProvisionOIDC,
	}
}

// RequirePermission wraps an http.HandlerFunc, returning 401 on a missing or invalid Bearer token or an unknown or deactivated user, and 403 on missing RBAC permission.
func (g *Guard) RequirePermission(permission string, next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		principal, ok, err := g.authenticate(r)
		if err != nil {
			web.WriteUnexpectedError(w, err)
			return
		}
		if !ok {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		if permission != "" && !principal.HasPermission(permission) {
			w.WriteHeader(http.StatusForbidden)
			return
		}

		ctx := context.WithValue(r.Context(), principalCtxKey{}, principal)
		next(w, r.WithContext(ctx))
	}
}

// Identify wraps a public endpoint that shows more to some callers. A caller without a valid Bearer token stays anonymous.
func (g *Guard) Identify(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		principal, ok, err := g.authenticate(r)
		if err != nil {
			web.WriteUnexpectedError(w, err)
			return
		}
		if ok {
			r = r.WithContext(context.WithValue(r.Context(), principalCtxKey{}, principal))
		}
		next(w, r)
	}
}

// authenticate reads the caller from the Bearer token. It returns false for a missing or invalid token.
func (g *Guard) authenticate(r *http.Request) (AuthPrincipal, bool, error) {
	authHeader := strings.TrimSpace(r.Header.Get("Authorization"))
	if !strings.HasPrefix(strings.ToLower(authHeader), "bearer ") {
		return AuthPrincipal{}, false, nil
	}
	claims, err := g.verify(strings.TrimSpace(authHeader[7:]))
	if err != nil {
		return AuthPrincipal{}, false, nil
	}
	perms, ok, err := g.resolvePermissions(r.Context(), claims)
	// An unknown or deactivated user holds no valid token, whatever its signature says.
	if err != nil || !ok {
		return AuthPrincipal{}, false, err
	}
	return AuthPrincipal{
		UserID:      perms.UserID,
		IdentityID:  claims.IdentityID,
		Email:       claims.Email,
		Permissions: perms.Permissions,
	}, true, nil
}

func (g *Guard) resolvePermissions(ctx context.Context, claims TokenClaims) (UserPermissions, bool, error) {
	cacheKey := "auth:permissions:" + claims.IdentityID
	cached, found, generation := g.cache.Get(cacheKey)
	if found {
		return cached, true, nil
	}

	res, err := g.permissionService.GetUserPermissions(ctx, claims.IdentityID)
	if err != nil {
		return UserPermissions{}, false, err
	}
	// The configured first administrator is provisioned even without auto-provisioning, and promoted if already known.
	// With an administrator in place that subject is an ordinary one.
	firstAdmin := false
	if claims.FirstAdmin {
		adminExists, err := g.permissionService.AdminExists(ctx)
		if err != nil {
			return UserPermissions{}, false, err
		}
		firstAdmin = !adminExists
	}
	if claims.IsOIDC && claims.Email != "" && (firstAdmin || res.IsFailure() && g.autoProvisionOIDC) {
		res, err = g.permissionService.GetOrProvisionExternalUser(ctx, ExternalIdentity{
			IdentityID: claims.IdentityID,
			Email:      claims.Email,
			FirstName:  claims.FirstName,
			LastName:   claims.LastName,
			FirstAdmin: firstAdmin,
		})
		if err != nil {
			return UserPermissions{}, false, err
		}
	}
	if res.IsFailure() {
		return UserPermissions{}, false, nil
	}

	g.cache.SetIfCurrent(cacheKey, res.Value(), time.Minute, generation)
	return res.Value(), true, nil
}

func CustomerScope(w http.ResponseWriter, r *http.Request, managePermission string) (*uuid.UUID, bool) {
	principal, ok := PrincipalFromContext(r.Context())
	if !ok {
		w.WriteHeader(http.StatusUnauthorized)
		return nil, false
	}
	if principal.HasPermission(managePermission) {
		return nil, true
	}
	return &principal.UserID, true
}
