package presentation_test

import (
	"bytes"
	"context"
	"encoding/json"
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
)

type stubVerifier struct {
	claims application.TokenClaims
	err    error
}

func (v stubVerifier) VerifyToken(_ string) (application.TokenClaims, error) {
	return v.claims, v.err
}

type stubPermSvc struct {
	getRes  domain.Result[application.UserPermissions]
	getErr  error
	provRes domain.Result[application.UserPermissions]
	provErr error
	provCnt int
}

func (s *stubPermSvc) GetUserPermissions(_ context.Context, _ string) (domain.Result[application.UserPermissions], error) {
	return s.getRes, s.getErr
}

func (s *stubPermSvc) GetOrProvisionExternalUser(_ context.Context, _ application.ExternalIdentity) (domain.Result[application.UserPermissions], error) {
	s.provCnt++
	return s.provRes, s.provErr
}

type stubCache struct {
	items map[string]any
}

func (c *stubCache) Get(key string) (any, bool) {
	v, ok := c.items[key]
	return v, ok
}
func (c *stubCache) Set(key string, val any, _ time.Duration) { c.items[key] = val }
func (c *stubCache) Remove(key string)                        { delete(c.items, key) }

type stubTracer struct {
	calls int
	last  string
}

func (s *stubTracer) RecordSpan(name string, _ int, _ string, _, _ time.Time, _ map[string]string, errMsg string) string {
	s.calls++
	s.last = name + "|" + errMsg
	return "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
}

func TestWriteJSONAndProblemVariants(t *testing.T) {
	rec := httptest.NewRecorder()
	presentation.WriteJSON(rec, http.StatusCreated, map[string]string{"ok": "yes"})
	if rec.Code != http.StatusCreated || !strings.Contains(rec.Header().Get("Content-Type"), "application/json") {
		t.Fatalf("unexpected WriteJSON response: code=%d ct=%s", rec.Code, rec.Header().Get("Content-Type"))
	}

	cases := []struct {
		err        domain.Error
		wantStatus int
		wantErrors int
	}{
		{domain.NewValidation(domain.NewValidationFieldError("F.Bad", "bad")), http.StatusBadRequest, 1},
		{domain.NewProblem("Dom.Prob", "problem"), http.StatusBadRequest, 0},
		{domain.NewNotFound("Dom.Missing", "missing"), http.StatusNotFound, 0},
		{domain.NewConflict("Dom.Conflict", "conflict"), http.StatusConflict, 0},
		{domain.NewFailure("Srv.Fail", "fail"), http.StatusInternalServerError, 0},
	}

	for _, tc := range cases {
		w := httptest.NewRecorder()
		presentation.WriteProblem(w, tc.err)
		if w.Code != tc.wantStatus {
			t.Fatalf("WriteProblem(%v) status=%d want %d", tc.err.Type, w.Code, tc.wantStatus)
		}
		var pd presentation.ProblemDetails
		if err := json.Unmarshal(w.Body.Bytes(), &pd); err != nil {
			t.Fatalf("invalid ProblemDetails JSON: %v", err)
		}
		if pd.Status != tc.wantStatus || len(pd.Errors) != tc.wantErrors {
			t.Fatalf("unexpected ProblemDetails: %+v", pd)
		}
	}

	w := httptest.NewRecorder()
	presentation.WriteUnexpectedError(w, errors.New("db down"))
	if w.Code != http.StatusInternalServerError {
		t.Fatalf("WriteUnexpectedError status=%d want 500", w.Code)
	}
}

func TestDecodeJSONAndParsePathUUID(t *testing.T) {
	type payload struct {
		Name string `json:"name"`
	}

	// Nil body
	rNil := &http.Request{Body: nil}
	var p payload
	if verr, ok := presentation.DecodeJSON(rNil, &p); ok || verr.Type != domain.ErrorTypeValidation {
		t.Fatal("expected DecodeJSON nil body to fail validation")
	}
	if _, ok := presentation.DecodeOptionalJSON(rNil, &p); !ok {
		t.Fatal("expected DecodeOptionalJSON nil body to succeed")
	}

	// Empty EOF body
	rEmpty := httptest.NewRequest(http.MethodPost, "/", bytes.NewReader(nil))
	if verr, ok := presentation.DecodeJSON(rEmpty, &p); ok || verr.Type != domain.ErrorTypeValidation {
		t.Fatal("expected DecodeJSON empty body to fail validation")
	}
	rEmpty2 := httptest.NewRequest(http.MethodPost, "/", bytes.NewReader(nil))
	if _, ok := presentation.DecodeOptionalJSON(rEmpty2, &p); !ok {
		t.Fatal("expected DecodeOptionalJSON empty body to succeed")
	}

	// Malformed JSON
	rBad := httptest.NewRequest(http.MethodPost, "/", strings.NewReader("{bad"))
	if verr, ok := presentation.DecodeJSON(rBad, &p); ok || verr.Type != domain.ErrorTypeValidation {
		t.Fatal("expected DecodeJSON malformed JSON to fail")
	}
	rBad2 := httptest.NewRequest(http.MethodPost, "/", strings.NewReader("{bad"))
	if verr, ok := presentation.DecodeOptionalJSON(rBad2, &p); ok || verr.Type != domain.ErrorTypeValidation {
		t.Fatal("expected DecodeOptionalJSON malformed JSON to fail")
	}

	// Valid JSON
	rGood := httptest.NewRequest(http.MethodPost, "/", strings.NewReader(`{"name":"orbit"}`))
	if _, ok := presentation.DecodeJSON(rGood, &p); !ok || p.Name != "orbit" {
		t.Fatalf("DecodeJSON failed: %+v", p)
	}
	p = payload{}
	rGood2 := httptest.NewRequest(http.MethodPost, "/", strings.NewReader(`{"name":"opt"}`))
	if _, ok := presentation.DecodeOptionalJSON(rGood2, &p); !ok || p.Name != "opt" {
		t.Fatalf("DecodeOptionalJSON failed: %+v", p)
	}

	// ParsePathUUID
	mux := http.NewServeMux()
	validID := uuid.New()
	mux.HandleFunc("GET /items/{id}", func(w http.ResponseWriter, r *http.Request) {
		id, ok := presentation.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}
		presentation.WriteJSON(w, http.StatusOK, map[string]string{"id": id.String()})
	})

	wBad := httptest.NewRecorder()
	mux.ServeHTTP(wBad, httptest.NewRequest(http.MethodGet, "/items/not-a-uuid", nil))
	if wBad.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for invalid UUID, got %d", wBad.Code)
	}

	wNil := httptest.NewRecorder()
	mux.ServeHTTP(wNil, httptest.NewRequest(http.MethodGet, "/items/"+uuid.Nil.String(), nil))
	if wNil.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for nil UUID, got %d", wNil.Code)
	}

	wGood := httptest.NewRecorder()
	mux.ServeHTTP(wGood, httptest.NewRequest(http.MethodGet, "/items/"+validID.String(), nil))
	if wGood.Code != http.StatusOK {
		t.Fatalf("expected 200 for valid UUID, got %d", wGood.Code)
	}
}

func TestGuardAuthRBACAndOIDCJIT(t *testing.T) {
	uid := uuid.New()
	cache := &stubCache{items: make(map[string]any)}
	perms := application.UserPermissions{
		UserID:      uid,
		Permissions: map[string]struct{}{"orders:read": {}},
	}

	// Missing Authorization header -> 401
	g := presentation.NewGuard(stubVerifier{}, &stubPermSvc{}, cache, true)
	h := g.RequirePermission("orders:read", func(w http.ResponseWriter, r *http.Request) {
		p, ok := presentation.PrincipalFromContext(r.Context())
		if !ok || !p.HasPermission("orders:read") || p.HasPermission("orders:manage") {
			t.Fatal("unexpected principal in context")
		}
		w.WriteHeader(http.StatusOK)
	})

	w := httptest.NewRecorder()
	h(w, httptest.NewRequest(http.MethodGet, "/", nil))
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 missing header, got %d", w.Code)
	}

	// Verifier error -> 401
	gErr := presentation.NewGuard(stubVerifier{err: errors.New("bad sig")}, &stubPermSvc{}, cache, true)
	w = httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodGet, "/", nil)
	req.Header.Set("Authorization", "Bearer bad")
	gErr.RequirePermission("orders:read", func(w http.ResponseWriter, _ *http.Request) {})(w, req)
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 invalid token, got %d", w.Code)
	}

	// Permission service infrastructure error -> 500
	g500 := presentation.NewGuard(
		stubVerifier{claims: application.TokenClaims{IdentityID: "id-500"}},
		&stubPermSvc{getErr: errors.New("db down")},
		&stubCache{items: map[string]any{}},
		true,
	)
	w = httptest.NewRecorder()
	g500.RequirePermission("orders:read", func(w http.ResponseWriter, _ *http.Request) {})(w, req)
	if w.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 on permSvc error, got %d", w.Code)
	}

	// Missing permissions (non-OIDC) -> 403
	g403 := presentation.NewGuard(
		stubVerifier{claims: application.TokenClaims{IdentityID: "id-missing"}},
		&stubPermSvc{getRes: domain.Failure[application.UserPermissions](domain.NewNotFound("NF", "nf"))},
		&stubCache{items: map[string]any{}},
		false,
	)
	w = httptest.NewRecorder()
	g403.RequirePermission("orders:read", func(w http.ResponseWriter, _ *http.Request) {})(w, req)
	if w.Code != http.StatusForbidden {
		t.Fatalf("expected 403 when user has no permissions, got %d", w.Code)
	}

	// OIDC JIT error -> 500
	gOidcErr := presentation.NewGuard(
		stubVerifier{claims: application.TokenClaims{IdentityID: "oidc-err", Email: "e@orbit.io", IsOIDC: true}},
		&stubPermSvc{
			getRes:  domain.Failure[application.UserPermissions](domain.NewNotFound("NF", "nf")),
			provErr: errors.New("jit db error"),
		},
		&stubCache{items: map[string]any{}},
		true,
	)
	w = httptest.NewRecorder()
	gOidcErr.RequirePermission("orders:read", func(w http.ResponseWriter, _ *http.Request) {})(w, req)
	if w.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 on OIDC JIT error, got %d", w.Code)
	}

	// OIDC JIT success -> 200, then second call hits cache, then insufficient perm -> 403
	permSvc := &stubPermSvc{
		getRes:  domain.Failure[application.UserPermissions](domain.NewNotFound("NF", "nf")),
		provRes: domain.Success(perms),
	}
	oidcCache := &stubCache{items: map[string]any{}}
	gOidc := presentation.NewGuard(
		stubVerifier{claims: application.TokenClaims{IdentityID: "oidc-1", Email: "oidc@orbit.io", IsOIDC: true, FirstName: "O", LastName: "U"}},
		permSvc,
		oidcCache,
		true,
	)
	w = httptest.NewRecorder()
	gOidc.RequirePermission("orders:read", func(w http.ResponseWriter, r *http.Request) {
		p, ok := presentation.PrincipalFromContext(r.Context())
		if !ok || p.UserID != uid || !p.HasPermission("orders:read") {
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

func TestCORSAndTraceAndRecoveryMiddleware(t *testing.T) {
	inner := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/panic":
			panic("boom")
		case "/err500":
			w.WriteHeader(http.StatusInternalServerError)
		default:
			w.WriteHeader(http.StatusOK)
		}
	})

	tracer := &stubTracer{}
	h := presentation.CORSMiddleware(
		[]string{"http://localhost:3000/"},
		presentation.TraceAndRecoveryMiddleware(tracer, inner),
	)

	// Allowed origin + OPTIONS preflight with default headers
	optReq := httptest.NewRequest(http.MethodOptions, "/api/test", nil)
	optReq.Header.Set("Origin", "http://localhost:3000")
	w := httptest.NewRecorder()
	h.ServeHTTP(w, optReq)
	if w.Code != http.StatusNoContent || w.Header().Get("Access-Control-Allow-Origin") != "http://localhost:3000" {
		t.Fatalf("unexpected CORS preflight response: code=%d headers=%v", w.Code, w.Header())
	}

	// Allowed origin + explicit Access-Control-Request-Headers + valid incoming traceparent
	const validTP = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
	okReq := httptest.NewRequest(http.MethodGet, "/ok", nil)
	okReq.Header.Set("Origin", "http://localhost:3000")
	okReq.Header.Set("Access-Control-Request-Headers", "X-Custom")
	okReq.Header.Set("traceparent", validTP)
	w = httptest.NewRecorder()
	h.ServeHTTP(w, okReq)
	if w.Code != http.StatusOK || w.Header().Get("traceparent") != validTP || w.Header().Get("Access-Control-Allow-Headers") != "X-Custom" {
		t.Fatalf("unexpected normal response: code=%d tp=%s", w.Code, w.Header().Get("traceparent"))
	}

	// 500 status records error span & generates new traceparent for invalid header
	errReq := httptest.NewRequest(http.MethodGet, "/err500", nil)
	errReq.Header.Set("traceparent", "invalid")
	w = httptest.NewRecorder()
	h.ServeHTTP(w, errReq)
	if w.Code != http.StatusInternalServerError || !strings.HasPrefix(w.Header().Get("traceparent"), "00-") {
		t.Fatalf("unexpected 500 response: code=%d tp=%s", w.Code, w.Header().Get("traceparent"))
	}

	// Panic recovery returns 500 ProblemDetails & records panic span
	panicReq := httptest.NewRequest(http.MethodGet, "/panic", nil)
	w = httptest.NewRecorder()
	h.ServeHTTP(w, panicReq)
	if w.Code != http.StatusInternalServerError || !strings.Contains(tracer.last, "panic: boom") {
		t.Fatalf("unexpected panic recovery: code=%d lastSpan=%s", w.Code, tracer.last)
	}
}
