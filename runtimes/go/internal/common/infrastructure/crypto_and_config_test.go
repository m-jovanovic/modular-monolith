package infrastructure_test

import (
	"encoding/hex"
	"strings"
	"testing"

	"github.com/google/uuid"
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
}

func TestParseDatabaseURLSupportsPostgresURLAndADONETConnectionString(t *testing.T) {
	directURL := "postgres://orbit:orbit_dev_password@postgres:5432/orbit"
	parsedDirect, err := infrastructure.ParseDatabaseURL(directURL)
	if err != nil || parsedDirect != directURL {
		t.Fatalf("expected direct URL unchanged, got %q (err=%v)", parsedDirect, err)
	}

	ado := "Host=postgres;Port=5432;Database=orbit;Username=orbit;Password=orbit_dev_password;Include Error Detail=true"
	parsedADO, err := infrastructure.ParseDatabaseURL(ado)
	if err != nil {
		t.Fatalf("unexpected error parsing ADO.NET string: %v", err)
	}
	if !strings.HasPrefix(parsedADO, "postgres://orbit:orbit_dev_password@postgres:5432/orbit") {
		t.Fatalf("unexpected parsed ADO.NET URL: %s", parsedADO)
	}
}

func TestJWTRoundTripAndW3CTraceParentPropagation(t *testing.T) {
	mgr := infrastructure.NewJWTManager(infrastructure.Config{
		AuthMode:               "LocalJwt",
		JwtIssuer:              "orbit-api",
		JwtAudience:            "orbit-web",
		JwtSecretKey:           "orbit-local-development-jwt-signing-key-change-in-production!",
		JwtExpirationInMinutes: 60,
	})

	uid := uuid.New()
	token, err := mgr.CreateToken(uid, uid.String(), "admin@orbit.io", []string{"Admin"})
	if err != nil {
		t.Fatalf("CreateToken failed: %v", err)
	}

	claims, err := mgr.VerifyToken(token)
	if err != nil {
		t.Fatalf("VerifyToken failed: %v", err)
	}
	if claims.Subject != uid.String() || claims.Email != "admin@orbit.io" {
		t.Fatalf("unexpected claims: %+v", claims)
	}

	incoming := "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
	tid, pid, sid, child := infrastructure.GenerateChildOrRootTraceParent(incoming)
	if tid != "4bf92f3577b34da6a3ce929d0e0e4736" || pid != "00f067aa0ba902b7" || len(sid) != 16 {
		t.Fatalf("unexpected child trace components: tid=%s pid=%s sid=%s", tid, pid, sid)
	}
	if !strings.HasPrefix(child, "00-4bf92f3577b34da6a3ce929d0e0e4736-") {
		t.Fatalf("expected child traceparent to preserve incoming traceId, got %s", child)
	}
}
