package common_test

import (
	"testing"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
)

func TestQualifiedTableRejectsUnsafeNames(t *testing.T) {
	if got := common.QualifiedTable("orders", "outbox_messages"); got != "orders.outbox_messages" {
		t.Fatalf("QualifiedTable = %q", got)
	}
	defer func() {
		if recover() == nil {
			t.Fatal("expected a panic for a name that is not a plain identifier")
		}
	}()
	common.QualifiedTable("orders; DROP TABLE x", "outbox_messages")
}

func TestEventBusTransportIsParsedCaseInsensitively(t *testing.T) {
	t.Setenv("ASPNETCORE_ENVIRONMENT", "Development")
	t.Setenv("Authentication__Mode", "LocalJwt")
	t.Setenv("Jwt__SecretKey", "modular-monolith-local-development-jwt-signing-key-do-not-use-in-production-64b!")
	t.Setenv("EventBus__Transport", "rabbitmq")
	cfg, err := common.LoadConfigFromEnv()
	if err != nil || cfg.EventBusTransport != "RabbitMq" {
		t.Fatalf("expected RabbitMq, got %q (err=%v)", cfg.EventBusTransport, err)
	}
	t.Setenv("EventBus__Transport", "Kafka")
	if _, err := common.LoadConfigFromEnv(); err == nil {
		t.Fatal("expected an unknown transport to be rejected")
	}
}
