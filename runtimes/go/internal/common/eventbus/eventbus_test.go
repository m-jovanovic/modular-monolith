package eventbus_test

import (
	"context"
	"errors"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
)

type sampleEvent struct {
	id       uuid.UUID
	occurred time.Time
	typeName string
}

func (e sampleEvent) EventID() uuid.UUID       { return e.id }
func (e sampleEvent) OccurredOnUTC() time.Time { return e.occurred }
func (e sampleEvent) EventTypeName() string    { return e.typeName }

func TestBuildTopicNameMatchesCanonicalConvention(t *testing.T) {
	cases := map[string]string{
		"UserRegisteredIntegrationEvent":     "user-registered",
		"UserProfileUpdatedIntegrationEvent": "user-profile-updated",
		"ProductPublishedIntegrationEvent":   "product-published",
		"OrderStockReservedIntegrationEvent": "order-stock-reserved",
		"OrderStockRejectedIntegrationEvent": "order-stock-rejected",
		"ShipmentDispatchedIntegrationEvent": "shipment-dispatched",
	}
	for input, want := range cases {
		if got := eventbus.BuildTopicName(input); got != want {
			t.Errorf("BuildTopicName(%q) = %q, want %q", input, got, want)
		}
	}
}

func TestChannelEventBusIsolatesFailingSubscriberRetriesDeadLettersAndReplays(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	reg := eventbus.NewRegistry()

	var healthyDelivered atomic.Int32
	var flakyAttempts atomic.Int32
	var shouldFail atomic.Bool
	shouldFail.Store(true)

	reg.Subscribe("OrderStockReservedIntegrationEvent", "orders.order-stock-reserved", "OrdersHandler", func(_ context.Context, _ application.IntegrationEvent) error {
		healthyDelivered.Add(1)
		return nil
	})

	reg.Subscribe("OrderStockReservedIntegrationEvent", "shipments.order-stock-reserved", "FlakyShipmentsHandler", func(_ context.Context, _ application.IntegrationEvent) error {
		flakyAttempts.Add(1)
		if shouldFail.Load() {
			return errors.New("simulated transient database timeout")
		}
		return nil
	})

	reg.Subscribe("UserRegisteredIntegrationEvent", "orders.user-registered", "UnrelatedTopicHandler", func(_ context.Context, _ application.IntegrationEvent) error {
		t.Error("unrelated topic subscriber should never be invoked")
		return nil
	})

	bus := eventbus.NewChannelEventBus(reg, eventbus.Options{
		ChannelCapacity:     32,
		MaxDeliveryAttempts: 3,
		InitialRetryDelayMs: 5,
	}, nil)
	bus.Start(ctx)

	evt := sampleEvent{
		id:       uuid.New(),
		occurred: time.Now().UTC(),
		typeName: "OrderStockReservedIntegrationEvent",
	}
	if err := bus.Publish(ctx, evt); err != nil {
		t.Fatalf("Publish failed: %v", err)
	}

	if !bus.WaitForIdle(ctx, 3*time.Second) {
		t.Fatal("timed out waiting for EventBus idle")
	}

	if healthyDelivered.Load() != 1 {
		t.Fatalf("expected healthy sibling subscriber to deliver 1 message, got %d", healthyDelivered.Load())
	}
	if flakyAttempts.Load() != 3 {
		t.Fatalf("expected failing subscriber to attempt 3 times, got %d", flakyAttempts.Load())
	}

	snap := bus.GetSnapshot()
	if snap.TotalPublished != 1 || snap.TotalDelivered != 1 || snap.TotalRetried != 2 || snap.TotalDeadLettered != 1 {
		t.Fatalf("unexpected snapshot counters: %+v", snap)
	}
	if len(snap.DeadLetters) != 1 {
		t.Fatalf("expected 1 dead letter, got %d", len(snap.DeadLetters))
	}

	// Heal the subscriber and replay the dead-lettered message.
	shouldFail.Store(false)
	dlID, err := uuid.Parse(snap.DeadLetters[0].ID)
	if err != nil {
		t.Fatalf("invalid dead letter UUID: %v", err)
	}
	replayed, err := bus.ReplayDeadLetter(ctx, dlID)
	if err != nil || !replayed {
		t.Fatalf("ReplayDeadLetter failed: replayed=%v err=%v", replayed, err)
	}
	if !bus.WaitForIdle(ctx, 2*time.Second) {
		t.Fatal("timed out waiting for replay idle")
	}

	afterReplay := bus.GetSnapshot()
	if len(afterReplay.DeadLetters) != 0 || afterReplay.TotalDelivered != 2 {
		t.Fatalf("expected 0 dead letters and 2 total deliveries after replay, got %+v", afterReplay)
	}
}

func TestSubscribingAfterFreezePanics(t *testing.T) {
	reg := eventbus.NewRegistry()
	reg.Freeze(16)

	defer func() {
		if r := recover(); r == nil {
			t.Fatal("expected Subscribe after Freeze to panic")
		}
	}()

	reg.Subscribe("UserRegisteredIntegrationEvent", "late.sub", "LateHandler", func(_ context.Context, _ application.IntegrationEvent) error {
		return nil
	})
}
