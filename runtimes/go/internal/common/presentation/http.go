package presentation

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

// ValidationErrorItem matches the RFC 7231/9457 ProblemDetails validation item contract.
type ValidationErrorItem struct {
	Code        string           `json:"code"`
	Description string           `json:"description"`
	Type        domain.ErrorType `json:"type"`
}

// ProblemDetails matches the RFC 7231/9457 ProblemDetails response envelope.
type ProblemDetails struct {
	Type   string                `json:"type"`
	Title  string                `json:"title"`
	Status int                   `json:"status"`
	Detail string                `json:"detail"`
	Errors []ValidationErrorItem `json:"errors,omitempty"`
}

// WriteJSON serializes a response payload as UTF-8 JSON with the given HTTP status code.
func WriteJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

// WriteProblem maps a domain.Error into an RFC 7231/9457 ProblemDetails JSON response.
func WriteProblem(w http.ResponseWriter, err domain.Error) {
	var problem ProblemDetails

	switch err.Type {
	case domain.ErrorTypeValidation:
		items := make([]ValidationErrorItem, 0, len(err.ValidationErrors))
		for _, ve := range err.ValidationErrors {
			items = append(items, ValidationErrorItem{
				Code:        ve.Code,
				Description: ve.Description,
				Type:        ve.Type,
			})
		}
		problem = ProblemDetails{
			Type:   "https://tools.ietf.org/html/rfc7231#section-6.5.1",
			Title:  err.Code,
			Status: http.StatusBadRequest,
			Detail: err.Description,
			Errors: items,
		}
	case domain.ErrorTypeProblem:
		problem = ProblemDetails{
			Type:   "https://tools.ietf.org/html/rfc7231#section-6.5.1",
			Title:  err.Code,
			Status: http.StatusBadRequest,
			Detail: err.Description,
		}
	case domain.ErrorTypeNotFound:
		problem = ProblemDetails{
			Type:   "https://tools.ietf.org/html/rfc7231#section-6.5.4",
			Title:  err.Code,
			Status: http.StatusNotFound,
			Detail: err.Description,
		}
	case domain.ErrorTypeConflict:
		problem = ProblemDetails{
			Type:   "https://tools.ietf.org/html/rfc7231#section-6.5.8",
			Title:  err.Code,
			Status: http.StatusConflict,
			Detail: err.Description,
		}
	default:
		problem = ProblemDetails{
			Type:   "https://tools.ietf.org/html/rfc7231#section-6.6.1",
			Title:  "Server failure",
			Status: http.StatusInternalServerError,
			Detail: "An unexpected error occurred.",
		}
	}

	w.Header().Set("Content-Type", "application/problem+json; charset=utf-8")
	w.WriteHeader(problem.Status)
	_ = json.NewEncoder(w).Encode(problem)
}

// WriteUnexpectedError writes a 500 ProblemDetails response for unexpected infrastructure errors.
func WriteUnexpectedError(w http.ResponseWriter, _ error) {
	WriteProblem(w, domain.NewFailure("Server.Failure", "An unexpected error occurred."))
}

// DecodeJSON decodes a JSON request body into dst, returning a 400 validation Problem on malformed JSON.
func DecodeJSON(r *http.Request, dst any) (domain.Error, bool) {
	if r.Body == nil {
		return domain.NewValidation(domain.NewValidationFieldError("Request.BodyRequired", "Request body is required.")), false
	}
	defer func() { _ = r.Body.Close() }()

	dec := json.NewDecoder(r.Body)
	if err := dec.Decode(dst); err != nil {
		if errors.Is(err, io.EOF) {
			return domain.NewValidation(domain.NewValidationFieldError("Request.BodyRequired", "Request body is required.")), false
		}
		return domain.NewValidation(domain.NewValidationFieldError("Request.InvalidJson", "Malformed JSON request payload.")), false
	}
	return domain.Error{}, true
}

// DecodeOptionalJSON decodes an optional JSON request body; empty EOF bodies leave dst at its zero/default value.
func DecodeOptionalJSON(r *http.Request, dst any) (domain.Error, bool) {
	if r.Body == nil {
		return domain.Error{}, true
	}
	defer func() { _ = r.Body.Close() }()

	dec := json.NewDecoder(r.Body)
	if err := dec.Decode(dst); err != nil {
		if errors.Is(err, io.EOF) {
			return domain.Error{}, true
		}
		return domain.NewValidation(domain.NewValidationFieldError("Request.InvalidJson", "Malformed JSON request payload.")), false
	}
	return domain.Error{}, true
}

// ParsePathUUID parses a route parameter UUID or writes a 400 validation error.
func ParsePathUUID(w http.ResponseWriter, r *http.Request, paramName string) (uuid.UUID, bool) {
	raw := strings.TrimSpace(r.PathValue(paramName))
	id, err := uuid.Parse(raw)
	if err != nil || id == uuid.Nil {
		WriteProblem(w, domain.NewValidation(
			domain.NewValidationFieldError(paramName+".Invalid", fmt.Sprintf("Route parameter '%s' must be a valid UUID.", paramName)),
		))
		return uuid.Nil, false
	}
	return id, true
}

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
	verifier          application.TokenVerifier
	permissionService application.PermissionService
	cache             *application.Cache
	autoProvisionOIDC bool
}

func NewGuard(
	verifier application.TokenVerifier,
	permissionService application.PermissionService,
	cache *application.Cache,
	autoProvisionOIDC bool,
) *Guard {
	return &Guard{
		verifier:          verifier,
		permissionService: permissionService,
		cache:             cache,
		autoProvisionOIDC: autoProvisionOIDC,
	}
}

// RequirePermission wraps an http.HandlerFunc, returning 401 on missing/invalid Bearer token and 403 on missing RBAC permission.
func (g *Guard) RequirePermission(permission string, next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		authHeader := strings.TrimSpace(r.Header.Get("Authorization"))
		if !strings.HasPrefix(strings.ToLower(authHeader), "bearer ") {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		rawToken := strings.TrimSpace(authHeader[7:])
		claims, err := g.verifier.VerifyToken(rawToken)
		if err != nil {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}

		perms, ok, err := g.resolvePermissions(r.Context(), claims)
		if err != nil {
			WriteUnexpectedError(w, err)
			return
		}
		if !ok {
			w.WriteHeader(http.StatusForbidden)
			return
		}

		if permission != "" && !perms.Has(permission) {
			w.WriteHeader(http.StatusForbidden)
			return
		}

		principal := AuthPrincipal{
			UserID:      perms.UserID,
			IdentityID:  claims.IdentityID,
			Email:       claims.Email,
			Permissions: perms.Permissions,
		}
		ctx := context.WithValue(r.Context(), principalCtxKey{}, principal)
		next(w, r.WithContext(ctx))
	}
}

func (g *Guard) resolvePermissions(ctx context.Context, claims application.TokenClaims) (application.UserPermissions, bool, error) {
	cacheKey := "auth:permissions:" + claims.IdentityID
	if cached, found := g.cache.Get(cacheKey); found {
		if up, ok := cached.(application.UserPermissions); ok {
			return up, true, nil
		}
	}

	res, err := g.permissionService.GetUserPermissions(ctx, claims.IdentityID)
	if err != nil {
		return application.UserPermissions{}, false, err
	}
	if res.IsFailure() && claims.IsOIDC && g.autoProvisionOIDC && claims.Email != "" {
		res, err = g.permissionService.GetOrProvisionExternalUser(ctx, application.ExternalIdentity{
			IdentityID: claims.IdentityID,
			Email:      claims.Email,
			FirstName:  claims.FirstName,
			LastName:   claims.LastName,
		})
		if err != nil {
			return application.UserPermissions{}, false, err
		}
	}
	if res.IsFailure() {
		return application.UserPermissions{}, false, nil
	}

	g.cache.Set(cacheKey, res.Value(), 5*time.Minute)
	return res.Value(), true, nil
}

// CORSMiddleware applies allowed-origin CORS headers and handles OPTIONS preflight requests.
func CORSMiddleware(allowedOrigins []string, next http.Handler) http.Handler {
	originSet := make(map[string]struct{}, len(allowedOrigins))
	for _, o := range allowedOrigins {
		originSet[strings.TrimRight(o, "/")] = struct{}{}
	}

	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		origin := strings.TrimRight(strings.TrimSpace(r.Header.Get("Origin")), "/")
		if origin != "" {
			if _, allowed := originSet[origin]; allowed {
				w.Header().Set("Access-Control-Allow-Origin", r.Header.Get("Origin"))
				w.Header().Set("Vary", "Origin")
				w.Header().Set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS")
				reqHeaders := r.Header.Get("Access-Control-Request-Headers")
				if reqHeaders == "" {
					reqHeaders = "Authorization, Content-Type, Accept, traceparent"
				}
				w.Header().Set("Access-Control-Allow-Headers", reqHeaders)
			}
		}

		if r.Method == http.MethodOptions {
			w.WriteHeader(http.StatusNoContent)
			return
		}

		next.ServeHTTP(w, r)
	})
}

type statusRecorder struct {
	http.ResponseWriter
	status int
}

func (sr *statusRecorder) WriteHeader(code int) {
	sr.status = code
	sr.ResponseWriter.WriteHeader(code)
}

// TraceAndRecoveryMiddleware extracts or generates W3C traceparent, recovers panics as 500 ProblemDetails, and records HTTP server spans.
func TraceAndRecoveryMiddleware(tracer application.SpanRecorder, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		incomingTP := strings.TrimSpace(r.Header.Get("traceparent"))
		activeTP := ensureValidTraceParent(incomingTP)
		w.Header().Set("traceparent", activeTP)

		ctx := application.WithTraceParent(r.Context(), activeTP)
		rec := &statusRecorder{ResponseWriter: w, status: http.StatusOK}
		startUTC := time.Now().UTC()

		defer func() {
			if recovered := recover(); recovered != nil {
				WriteProblem(rec, domain.NewFailure("Server.Panic", "An unexpected error occurred."))
				if tracer != nil {
					tracer.RecordSpan(
						fmt.Sprintf("%s %s", r.Method, r.URL.Path),
						application.SpanKindServer,
						incomingTP,
						startUTC,
						time.Now().UTC(),
						map[string]string{
							"http.request.method":       r.Method,
							"url.path":                  r.URL.Path,
							"http.response.status_code": "500",
						},
						fmt.Sprintf("panic: %v", recovered),
					)
				}
			}
		}()

		next.ServeHTTP(rec, r.WithContext(ctx))

		if tracer != nil {
			errMsg := ""
			if rec.status >= 500 {
				errMsg = fmt.Sprintf("HTTP %d", rec.status)
			}
			tracer.RecordSpan(
				fmt.Sprintf("%s %s", r.Method, r.URL.Path),
				application.SpanKindServer,
				incomingTP,
				startUTC,
				time.Now().UTC(),
				map[string]string{
					"http.request.method":       r.Method,
					"url.path":                  r.URL.Path,
					"http.response.status_code": fmt.Sprintf("%d", rec.status),
				},
				errMsg,
			)
		}
	})
}

func ensureValidTraceParent(tp string) string {
	parts := strings.Split(tp, "-")
	if len(parts) == 4 && len(parts[1]) == 32 && len(parts[2]) == 16 {
		if _, e1 := hex.DecodeString(parts[1]); e1 == nil {
			if _, e2 := hex.DecodeString(parts[2]); e2 == nil {
				return strings.ToLower(tp)
			}
		}
	}
	tb := make([]byte, 16)
	sb := make([]byte, 8)
	_, _ = rand.Read(tb)
	_, _ = rand.Read(sb)
	return fmt.Sprintf("00-%s-%s-01", hex.EncodeToString(tb), hex.EncodeToString(sb))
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
