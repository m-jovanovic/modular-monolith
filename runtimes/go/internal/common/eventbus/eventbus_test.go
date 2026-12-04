package eventbus_test

import (
	"context"
	"errors"
	"sync"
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

type recordingTracer struct {
	mu    sync.Mutex
	spans []string
}

func (r *recordingTracer) RecordSpan(name string, _ int, _ string, _, _ time.Time, _ map[string]string, _ string) string {
	r.mu.Lock()
	r.spans = append(r.spans, name)
	r.mu.Unlock()
	return "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
}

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
	tracer := &recordingTracer{}

	var healthyDelivered atomic.Int32
	var flakyAttempts atomic.Int32
	var shouldFail atomic.Bool
	shouldFail.Store(true)

	reg.Subscribe("OrderStockReservedIntegrationEvent", "orders.order-stock-reserved", "OrdersHandler", func(_ context.Context, _ application.IntegrationEvent) error {
		healthyDelivered.Add(1)
		return nil
	})
	// Duplicate registration (case-insensitive) should be ignored idempotently.
	reg.Subscribe("OrderStockReservedIntegrationEvent", "ORDERS.ORDER-STOCK-RESERVED", "DuplicateHandler", func(_ context.Context, _ application.IntegrationEvent) error {
		t.Error("duplicate subscription should not have been added")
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
	}, tracer)
	bus.Start(ctx)

	evt1 := sampleEvent{
		id:       uuid.New(),
		occurred: time.Now().UTC(),
		typeName: "OrderStockReservedIntegrationEvent",
	}
	if err := bus.Publish(application.WithConfirmedDelivery(ctx), evt1); err == nil {
		t.Fatal("confirmed publication must report a failed subscriber")
	}
	// Publish a second failing event so GetSnapshot sorts multiple dead letters.
	evt2 := sampleEvent{
		id:       uuid.New(),
		occurred: time.Now().UTC(),
		typeName: "OrderStockReservedIntegrationEvent",
	}
	if err := bus.Publish(ctx, evt2); err != nil {
		t.Fatalf("Publish 2 failed: %v", err)
	}

	// Publish to a topic with zero subscribers -> no error, totalPublished increments.
	if err := bus.Publish(ctx, sampleEvent{id: uuid.New(), occurred: time.Now().UTC(), typeName: "NoSubIntegrationEvent"}); err != nil {
		t.Fatalf("Publish with zero subscribers failed: %v", err)
	}

	if !bus.WaitForIdle(ctx, 3*time.Second) {
		t.Fatal("timed out waiting for EventBus idle")
	}

	if healthyDelivered.Load() != 2 {
		t.Fatalf("expected healthy sibling subscriber to deliver 2 messages, got %d", healthyDelivered.Load())
	}
	if flakyAttempts.Load() != 6 {
		t.Fatalf("expected failing subscriber to attempt 6 times, got %d", flakyAttempts.Load())
	}

	snap := bus.GetSnapshot()
	if snap.TotalPublished != 3 || snap.TotalDelivered != 2 || snap.TotalRetried != 4 || snap.TotalDeadLettered != 2 {
		t.Fatalf("unexpected snapshot counters: %+v", snap)
	}
	if len(snap.DeadLetters) != 2 {
		t.Fatalf("expected 2 dead letters, got %d", len(snap.DeadLetters))
	}

	// Replaying an unknown dead letter returns (false, nil).
	if replayed, err := bus.ReplayDeadLetter(ctx, uuid.New()); err != nil || replayed {
		t.Fatalf("expected (false, nil) for unknown dead letter, got (%v, %v)", replayed, err)
	}

	// Heal the subscriber and replay both dead-lettered messages.
	shouldFail.Store(false)
	for _, dl := range snap.DeadLetters {
		dlID, err := uuid.Parse(dl.ID)
		if err != nil {
			t.Fatalf("invalid dead letter UUID: %v", err)
		}
		replayed, err := bus.ReplayDeadLetter(ctx, dlID)
		if err != nil || !replayed {
			t.Fatalf("ReplayDeadLetter failed: replayed=%v err=%v", replayed, err)
		}
	}
	if !bus.WaitForIdle(ctx, 2*time.Second) {
		t.Fatal("timed out waiting for replay idle")
	}

	afterReplay := bus.GetSnapshot()
	if len(afterReplay.DeadLetters) != 0 || afterReplay.TotalDelivered != 4 {
		t.Fatalf("expected 0 dead letters and 4 total deliveries after replay, got %+v", afterReplay)
	}

	tracer.mu.Lock()
	spanCount := len(tracer.spans)
	tracer.mu.Unlock()
	if spanCount == 0 {
		t.Fatal("expected tracer to record producer/consumer spans")
	}
}

func TestRepeatedConfirmedFailuresKeepOneReplayableDeadLetter(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	registry := eventbus.NewRegistry()
	var fail atomic.Bool
	fail.Store(true)
	registry.Subscribe("SampleIntegrationEvent", "orders.sample", "SampleHandler", func(context.Context, application.IntegrationEvent) error {
		if fail.Load() {
			return errors.New("temporary")
		}
		return nil
	})
	bus := eventbus.NewChannelEventBus(registry, eventbus.Options{MaxDeliveryAttempts: 1}, nil)
	bus.Start(ctx)
	event := sampleEvent{id: uuid.New(), occurred: time.Now().UTC(), typeName: "SampleIntegrationEvent"}
	confirmed := application.WithConfirmedDelivery(ctx)
	var firstID string
	for i := 0; i < 2; i++ {
		if err := bus.Publish(confirmed, event); err == nil {
			t.Fatal("failed subscriber acknowledged")
		}
		letters := bus.GetSnapshot().DeadLetters
		if len(letters) != 1 || (i > 0 && letters[0].ID != firstID) {
			t.Fatalf("unstable dead letter: %+v", letters)
		}
		firstID = letters[0].ID
	}
	fail.Store(false)
	if err := bus.Publish(confirmed, event); err != nil {
		t.Fatal(err)
	}
	if len(bus.GetSnapshot().DeadLetters) != 0 {
		t.Fatal("recovered message remained dead-lettered")
	}
}

func TestSubscribingAfterFreezeAndEmptyNamePanic(t *testing.T) {
	t.Run("empty subscription name panics", func(t *testing.T) {
		reg := eventbus.NewRegistry()
		defer func() {
			if r := recover(); r == nil {
				t.Fatal("expected panic on empty subscription name")
			}
		}()
		reg.Subscribe("UserRegisteredIntegrationEvent", "   ", "H", func(_ context.Context, _ application.IntegrationEvent) error { return nil })
	})

	t.Run("subscribe after freeze panics", func(t *testing.T) {
		reg := eventbus.NewRegistry()
		reg.Freeze(4)  // also tests capacity clamping < 16
		reg.Freeze(16) // idempotent freeze

		defer func() {
			if r := recover(); r == nil {
				t.Fatal("expected Subscribe after Freeze to panic")
			}
		}()

		reg.Subscribe("UserRegisteredIntegrationEvent", "late.sub", "LateHandler", func(_ context.Context, _ application.IntegrationEvent) error {
			return nil
		})
	})
}

func TestEventBusDefaultsEdgeCasesAndCancellation(t *testing.T) {
	opts := eventbus.DefaultOptions()
	if opts.ChannelCapacity != 1024 || opts.MaxDeliveryAttempts != 3 || opts.InitialRetryDelayMs != 75 {
		t.Fatalf("unexpected DefaultOptions: %+v", opts)
	}

	reg := eventbus.NewRegistry()
	block := make(chan struct{})
	started := make(chan struct{}, 1)
	reg.Subscribe("OrderPlacedIntegrationEvent", "blocking.sub", "BlockingHandler", func(ctx context.Context, _ application.IntegrationEvent) error {
		select {
		case started <- struct{}{}:
		default:
		}
		select {
		case <-block:
			return errors.New("always fail")
		case <-ctx.Done():
			return ctx.Err()
		}
	})

	// Test option clamping (all < minimum).
	bus := eventbus.NewChannelEventBus(reg, eventbus.Options{
		ChannelCapacity:     0,
		MaxDeliveryAttempts: 0,
		InitialRetryDelayMs: 0,
	}, nil)

	// Nil event returns error.
	if err := bus.Publish(context.Background(), nil); err == nil {
		t.Fatal("expected error publishing nil event")
	}

	// Fill channel before Start so Publish with cancelled ctx hits ctx.Done().
	for i := 0; i < 16; i++ {
		if err := bus.Publish(context.Background(), sampleEvent{id: uuid.New(), occurred: time.Now().UTC(), typeName: "OrderPlacedIntegrationEvent"}); err != nil {
			t.Fatalf("fill publish %d failed: %v", i, err)
		}
	}
	cancelledCtx, cancelNow := context.WithCancel(context.Background())
	cancelNow()
	if err := bus.Publish(cancelledCtx, sampleEvent{id: uuid.New(), occurred: time.Now().UTC(), typeName: "OrderPlacedIntegrationEvent"}); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected context.Canceled when channel is full, got %v", err)
	}

	// WaitForIdle returns false while channel has pending items and times out.
	if bus.WaitForIdle(context.Background(), 30*time.Millisecond) {
		t.Fatal("expected WaitForIdle to return false with pending messages")
	}
	if bus.WaitForIdle(cancelledCtx, 500*time.Millisecond) {
		t.Fatal("expected WaitForIdle to return false with cancelled ctx")
	}

	runCtx, cancelRun := context.WithCancel(context.Background())
	bus.Start(runCtx)
	<-started

	// While handler is actively in-flight, WaitForIdle returns false on short timeout.
	if bus.WaitForIdle(context.Background(), 25*time.Millisecond) {
		t.Fatal("expected WaitForIdle to return false while handler is in-flight")
	}

	close(block)
	cancelRun()
}

func TestEventBusRetryCancelledDuringBackoff(t *testing.T) {
	reg := eventbus.NewRegistry()
	attempted := make(chan struct{}, 1)
	reg.Subscribe("OrderPlacedIntegrationEvent", "slowretry.sub", "SlowRetryHandler", func(_ context.Context, _ application.IntegrationEvent) error {
		select {
		case attempted <- struct{}{}:
		default:
		}
		return errors.New("fail for retry")
	})

	bus := eventbus.NewChannelEventBus(reg, eventbus.Options{
		ChannelCapacity:     16,
		MaxDeliveryAttempts: 3,
		InitialRetryDelayMs: 5000,
	}, nil)

	ctx, cancel := context.WithCancel(context.Background())
	bus.Start(ctx)
	_ = bus.Publish(ctx, sampleEvent{id: uuid.New(), occurred: time.Now().UTC(), typeName: "OrderPlacedIntegrationEvent"})
	<-attempted
	// Cancel while consumer is sleeping in retry backoff.
	cancel()
	time.Sleep(20 * time.Millisecond)
}

func TestWaitForIdleCancelledDuringConfirmSleep(t *testing.T) {
	reg := eventbus.NewRegistry()
	bus := eventbus.NewChannelEventBus(reg, eventbus.DefaultOptions(), nil)
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if bus.WaitForIdle(ctx, time.Second) {
		t.Fatal("expected WaitForIdle to return false on already cancelled context")
	}
}
