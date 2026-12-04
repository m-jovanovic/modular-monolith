package infrastructure_test

import (
	"context"
	"encoding/hex"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"
	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
)

func TestPBKDF2CrossRuntimeVectorAndConstantTimeVerification(t *testing.T) {
	hasher := infrastructure.NewPBKDF2PasswordHasher()

	salt, err := hex.DecodeString("000102030405060708090A0B0C0D0E0F")
	if err != nil {
		t.Fatalf("failed to decode test salt: %v", err)
	}

	got := hasher.HashWithSalt("Orbit!Admin123", salt)
	const want = "AEE12FFC94473B57590DA31B7A88C652F54DEE2FFD43394DDEEC51F0F9B6C646-000102030405060708090A0B0C0D0E0F"
	if got != want {
		t.Fatalf("PBKDF2 vector mismatch:\n got: %s\nwant: %s", got, want)
	}

	if !hasher.Verify("Orbit!Admin123", want) {
		t.Fatalf("expected Verify to succeed for matching password")
	}
	if hasher.Verify("Orbit!Wrong123", want) {
		t.Fatalf("expected Verify to fail for wrong password")
	}
	if hasher.Verify("Orbit!Admin123", "malformed-hash") {
		t.Fatalf("expected Verify to reject malformed hash")
	}
	if hasher.Verify("Orbit!Admin123", "nohyphen") {
		t.Fatalf("expected Verify to reject missing hyphen")
	}
	if hasher.Verify("Orbit!Admin123", "ZZZZ-0001") {
		t.Fatalf("expected Verify to reject invalid hex")
	}

	randomHash, err := hasher.Hash("Secret!Password1")
	if err != nil {
		t.Fatalf("Hash failed: %v", err)
	}
	if !hasher.Verify("Secret!Password1", randomHash) {
		t.Fatal("expected random-salt Hash to verify")
	}
}

func TestParseDatabaseURLAndLoadConfigFromEnv(t *testing.T) {
	directURL := "postgres://orbit:orbit_dev_password@postgres:5432/orbit"
	parsedDirect, err := infrastructure.ParseDatabaseURL(directURL)
	if err != nil || parsedDirect != directURL {
		t.Fatalf("expected direct URL unchanged, got %q (err=%v)", parsedDirect, err)
	}

	if _, err := infrastructure.ParseDatabaseURL("   "); err == nil {
		t.Fatal("expected error for empty DB URL")
	}

	ado := "Host=postgres;Port=5432;Database=orbit;Username=orbit;Password=orbit_dev_password;Include Error Detail=true;;invalidsegment"
	parsedADO, err := infrastructure.ParseDatabaseURL(ado)
	if err != nil {
		t.Fatalf("unexpected error parsing ADO.NET string: %v", err)
	}
	if !strings.HasPrefix(parsedADO, "postgres://orbit:orbit_dev_password@postgres:5432/orbit") {
		t.Fatalf("unexpected parsed ADO.NET URL: %s", parsedADO)
	}

	// ADO.NET defaults + username without password
	minimalADO, err := infrastructure.ParseDatabaseURL("User=readonly;SSL Mode=require")
	if err != nil {
		t.Fatalf("unexpected error parsing minimal ADO.NET string: %v", err)
	}
	if minimalADO != "postgres://readonly@localhost:5432/orbit?sslmode=require" {
		t.Fatalf("unexpected minimal ADO URL: %s", minimalADO)
	}

	// Default env loading
	t.Setenv("PORT", "8085;8086")
	t.Setenv("DATABASE_URL", "")
	t.Setenv("ConnectionStrings__Database", "")
	t.Setenv("Authentication__Mode", "LocalJwt")
	t.Setenv("Jwt__SecretKey", "0123456789abcdef0123456789abcdef-extra")
	t.Setenv("Database__ApplyMigrationsOnStartup", "notabool")
	t.Setenv("DATABASE_APPLY_MIGRATIONS", "false")
	t.Setenv("EventBus__ChannelCapacity", "notanint")
	t.Setenv("EVENTBUS_CHANNEL_CAPACITY", "256")
	t.Setenv("Cors__AllowedOrigins__0", "https://ops.orbit.io")

	cfg, err := infrastructure.LoadConfigFromEnv()
	if err != nil {
		t.Fatalf("LoadConfigFromEnv failed: %v", err)
	}
	if cfg.Port != "8085" || cfg.ApplyMigrationsOnStartup || cfg.EventBusChannelCapacity != 256 {
		t.Fatalf("unexpected loaded config: %+v", cfg)
	}
	if len(cfg.CorsAllowedOrigins) != 1 || cfg.CorsAllowedOrigins[0] != "https://ops.orbit.io" {
		t.Fatalf("unexpected CORS origins: %+v", cfg.CorsAllowedOrigins)
	}

	// Short JWT secret in LocalJwt mode should fail
	t.Setenv("Jwt__SecretKey", "too-short")
	if _, err := infrastructure.LoadConfigFromEnv(); err == nil {
		t.Fatal("expected error for short Jwt__SecretKey in LocalJwt mode")
	}

	// Default CORS origins when none configured + Oidc mode allows short secret
	t.Setenv("Cors__AllowedOrigins__0", "")
	t.Setenv("Authentication__Mode", "Oidc")
	cfgOidc, err := infrastructure.LoadConfigFromEnv()
	if err != nil {
		t.Fatalf("LoadConfigFromEnv in Oidc mode failed: %v", err)
	}
	if len(cfgOidc.CorsAllowedOrigins) != 4 {
		t.Fatalf("expected 4 default CORS origins, got %d", len(cfgOidc.CorsAllowedOrigins))
	}
}

func TestJWTRoundTripOIDCAndErrors(t *testing.T) {
	secret := "orbit-local-development-jwt-signing-key-change-in-production!"
	mgr := infrastructure.NewJWTManager(infrastructure.Config{
		AuthMode:               "LocalJwt",
		JwtIssuer:              "orbit-api",
		JwtAudience:            "orbit-web",
		JwtSecretKey:           secret,
		JwtExpirationInMinutes: 60,
	})

	if _, err := mgr.VerifyToken("   "); err == nil {
		t.Fatal("expected error for empty token")
	}
	if _, err := mgr.VerifyToken("not.a.jwt"); err == nil {
		t.Fatal("expected error for malformed token")
	}

	uid := uuid.New()
	token, err := mgr.CreateToken(uid, uid.String(), "admin@orbit.io", []string{"Admin"})
	if err != nil {
		t.Fatalf("CreateToken failed: %v", err)
	}

	claims, err := mgr.VerifyToken(token)
	if err != nil {
		t.Fatalf("VerifyToken failed: %v", err)
	}
	if claims.Subject != uid.String() || claims.Email != "admin@orbit.io" || claims.FirstName != "admin" || claims.LastName != "User" {
		t.Fatalf("unexpected claims: %+v", claims)
	}

	// Missing sub claim should fail
	noSubTok := jwt.NewWithClaims(jwt.SigningMethodHS256, jwt.MapClaims{
		"iss": "orbit-api",
		"aud": []string{"orbit-web"},
		"exp": time.Now().Add(time.Hour).Unix(),
	})
	noSubSigned, _ := noSubTok.SignedString([]byte(secret))
	if _, err := mgr.VerifyToken(noSubSigned); err == nil {
		t.Fatal("expected error for missing sub claim")
	}

	// OIDC mode with authority & audience + fallback identity_id = sub + explicit given/family names
	oidcMgr := infrastructure.NewJWTManager(infrastructure.Config{
		AuthMode:      "Oidc",
		JwtSecretKey:  secret,
		OidcAuthority: "https://idp.orbit.io",
		OidcAudience:  "orbit-api-oidc",
	})
	oidcTok := jwt.NewWithClaims(jwt.SigningMethodHS256, jwt.MapClaims{
		"sub":         "ext-sub-42",
		"email":       "ext@orbit.io",
		"given_name":  "Grace",
		"family_name": "Hopper",
		"iss":         "https://idp.orbit.io",
		"aud":         []string{"orbit-api-oidc"},
		"exp":         time.Now().Add(time.Hour).Unix(),
	})
	oidcSigned, _ := oidcTok.SignedString([]byte(secret))
	oidcClaims, err := oidcMgr.VerifyToken(oidcSigned)
	if err != nil {
		t.Fatalf("OIDC VerifyToken failed: %v", err)
	}
	if !oidcClaims.IsOIDC || oidcClaims.IdentityID != "ext-sub-42" || oidcClaims.FirstName != "Grace" || oidcClaims.LastName != "Hopper" {
		t.Fatalf("unexpected OIDC claims: %+v", oidcClaims)
	}
}

func TestClockCacheSignalAndOTLPTracer(t *testing.T) {
	clk := infrastructure.NewSystemClock()
	if clk.NowUTC().IsZero() {
		t.Fatal("SystemClock returned zero time")
	}

	cache := infrastructure.NewInMemoryCache()
	if _, ok := cache.Get("missing"); ok {
		t.Fatal("expected cache miss")
	}
	cache.Set("k1", "v1", time.Minute)
	if v, ok := cache.Get("k1"); !ok || v != "v1" {
		t.Fatalf("expected cache hit v1, got %v %v", v, ok)
	}
	cache.Set("expired", "old", -time.Second)
	if _, ok := cache.Get("expired"); ok {
		t.Fatal("expected expired key to miss")
	}
	cache.Remove("k1")
	if _, ok := cache.Get("k1"); ok {
		t.Fatal("expected removed key to miss")
	}

	sig := infrastructure.NewOutboxSignal()
	sig.Notify()
	sig.Notify() // second notify hits non-blocking default branch
	select {
	case <-sig.Chan():
	default:
		t.Fatal("expected signal on channel")
	}

	if _, _, ok := infrastructure.AmbientTx(context.Background()); ok {
		t.Fatal("expected no ambient tx on background context")
	}

	// Traceparent parsing edge cases
	badTPs := []string{
		"",
		"00-short-span-01",
		"00-zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz-00f067aa0ba902b7-01",
		"00-4bf92f3577b34da6a3ce929d0e0e4736-zzzzzzzzzzzzzzzz-01",
		"00-00000000000000000000000000000000-00f067aa0ba902b7-01",
		"00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01",
	}
	for _, tp := range badTPs {
		if _, _, ok := infrastructure.ParseW3CTraceParent(tp); ok {
			t.Fatalf("expected ParseW3CTraceParent(%q) to fail", tp)
		}
	}

	tid, pid, sid, rootTP := infrastructure.GenerateChildOrRootTraceParent("invalid")
	if len(tid) != 32 || pid != "" || len(sid) != 16 || !strings.HasPrefix(rootTP, "00-"+tid+"-"+sid) {
		t.Fatalf("unexpected root traceparent: tid=%s pid=%s sid=%s tp=%s", tid, pid, sid, rootTP)
	}

	incoming := "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
	tid, pid, sid, child := infrastructure.GenerateChildOrRootTraceParent(incoming)
	if tid != "4bf92f3577b34da6a3ce929d0e0e4736" || pid != "00f067aa0ba902b7" || len(sid) != 16 || !strings.HasPrefix(child, "00-4bf92f3577b34da6a3ce929d0e0e4736-") {
		t.Fatalf("unexpected child trace components: tid=%s pid=%s sid=%s child=%s", tid, pid, sid, child)
	}

	// Disabled tracer
	disabled := infrastructure.NewOTLPTracer(infrastructure.Config{OtelServiceName: "Orbit.Test"})
	if disabled.Enabled() || disabled.DisplayEndpoint() != nil {
		t.Fatal("expected tracer without endpoint to be disabled")
	}
	disabled.Start(context.Background())
	if tp := disabled.RecordSpan("noop", application.SpanKindInternal, "", time.Now().UTC(), time.Now().UTC(), nil, ""); !strings.HasPrefix(tp, "00-") {
		t.Fatalf("expected valid traceparent from disabled tracer, got %s", tp)
	}

	// gRPC-only endpoint sets display endpoint without HTTP export
	grpcOnly := infrastructure.NewOTLPTracer(infrastructure.Config{
		OtelServiceName: "Orbit.Test",
		OtelEndpoint:    "http://otel:4317",
		OtelProtocol:    "grpc",
	})
	if !grpcOnly.Enabled() || grpcOnly.DisplayEndpoint() == nil || *grpcOnly.DisplayEndpoint() != "http://otel:4317" {
		t.Fatal("expected grpc endpoint to populate DisplayEndpoint")
	}

	// HTTP OTLP export against httptest server (both /v1/traces suffix and batch flush + cancel flush)
	var received atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.ReadAll(r.Body)
		received.Add(1)
		w.WriteHeader(http.StatusOK)
	}))
	defer srv.Close()

	ctx, cancel := context.WithCancel(context.Background())
	tracer := infrastructure.NewOTLPTracer(infrastructure.Config{
		OtelServiceName: "Orbit.Test",
		OtelEndpoint:    srv.URL + "/",
	})
	if !tracer.Enabled() || tracer.DisplayEndpoint() == nil {
		t.Fatal("expected HTTP OTLP tracer to be enabled")
	}
	tracer.Start(ctx)

	now := time.Now().UTC()
	// Emit 65 spans to trigger immediate batch flush (64) plus 1 remaining for cancel flush, including errMsg & endUTC < startUTC
	for i := 0; i < 65; i++ {
		errMsg := ""
		end := now.Add(time.Millisecond)
		if i == 0 {
			errMsg = "simulated span error"
			end = now.Add(-time.Second)
		}
		tracer.RecordSpan("test.span", application.SpanKindInternal, incoming, now, end, map[string]string{"k": "v"}, errMsg)
	}
	// Also verify explicit /v1/traces suffix config
	tracerSuffix := infrastructure.NewOTLPTracer(infrastructure.Config{
		OtelServiceName:  "Orbit.Test",
		OtelHttpEndpoint: srv.URL + "/v1/traces",
	})
	if !tracerSuffix.Enabled() {
		t.Fatal("expected suffix OTLP tracer enabled")
	}

	time.Sleep(50 * time.Millisecond)
	cancel()
	time.Sleep(50 * time.Millisecond)
	if received.Load() < 1 {
		t.Fatalf("expected OTLP server to receive at least 1 batch, got %d", received.Load())
	}
}
