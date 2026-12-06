package eventbus_test

import (
	"context"
	"errors"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
)

type stockReserved struct {
	ID       uuid.UUID `json:"id"`
	Occurred time.Time `json:"occurredOnUtc"`
	OrderID  uuid.UUID `json:"orderId"`
}

func (e stockReserved) EventID() uuid.UUID       { return e.ID }
func (e stockReserved) OccurredOnUTC() time.Time { return e.Occurred }
func (stockReserved) EventTypeName() string      { return "OrderStockReservedIntegrationEvent" }

type userRegistered struct {
	ID       uuid.UUID `json:"id"`
	Occurred time.Time `json:"occurredOnUtc"`
}

func (e userRegistered) EventID() uuid.UUID       { return e.ID }
func (e userRegistered) OccurredOnUTC() time.Time { return e.Occurred }
func (userRegistered) EventTypeName() string      { return "UserRegisteredIntegrationEvent" }

type noSubscribers struct{ userRegistered }

func (noSubscribers) EventTypeName() string { return "NoSubscribersIntegrationEvent" }

func newEvent() stockReserved {
	return stockReserved{ID: uuid.New(), Occurred: time.Now().UTC(), OrderID: uuid.New()}
}

func fastOptions() eventbus.Options {
	return eventbus.Options{ChannelCapacity: 32, MaxDeliveryAttempts: 3, InitialRetryDelayMs: 2}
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

func TestInMemoryBusIsolatesAFailingSubscriberDeadLettersAndReplays(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	subs := eventbus.NewSubscriptions()
	var healthy, flaky atomic.Int32
	var failing atomic.Bool
	failing.Store(true)

	eventbus.Subscribe(subs, "orders.order-stock-reserved", "OrdersHandler", func(context.Context, stockReserved) error {
		healthy.Add(1)
		return nil
	})
	eventbus.Subscribe(subs, "shipments.order-stock-reserved", "ShipmentsHandler", func(context.Context, stockReserved) error {
		flaky.Add(1)
		if failing.Load() {
			return errors.New("simulated transient database timeout")
		}
		return nil
	})
	eventbus.Subscribe(subs, "orders.user-registered", "UnrelatedHandler", func(context.Context, userRegistered) error {
		t.Error("an unrelated topic's subscriber must never run")
		return nil
	})

	dispatcher := eventbus.NewDispatcher(fastOptions(), nil)
	bus := eventbus.NewInMemoryBus(subs, dispatcher, nil)
	diagnostics := eventbus.NewDiagnostics(bus, subs, dispatcher)

	if err := bus.Publish(ctx, newEvent()); err == nil {
		t.Fatal("publishing before Start must fail")
	}
	bus.Start(ctx)

	evt := newEvent()
	if err := bus.Publish(ctx, evt); err == nil {
		t.Fatal("publish must report the subscriber that dead-lettered the event")
	}
	if err := bus.Publish(ctx, noSubscribers{}); err != nil {
		t.Fatalf("publishing to a topic with no subscribers must succeed: %v", err)
	}
	if !diagnostics.WaitForIdle(ctx, 3*time.Second) {
		t.Fatal("timed out waiting for idle")
	}

	if healthy.Load() != 1 || flaky.Load() != 3 {
		t.Fatalf("expected the healthy subscriber once and the flaky one 3 times, got %d and %d", healthy.Load(), flaky.Load())
	}

	snap := diagnostics.Snapshot(ctx)
	if snap.Transport != "in-memory" || snap.TotalPublished != 2 || snap.TotalDelivered != 1 || snap.TotalRetried != 2 || snap.TotalDeadLettered != 1 {
		t.Fatalf("unexpected snapshot: %+v", snap)
	}
	if len(snap.Subscriptions) != 3 || snap.Subscriptions[0].TopicName != "order-stock-reserved" {
		t.Fatalf("expected 3 subscriptions sorted by topic, got %+v", snap.Subscriptions)
	}

	// Publishing the same event again and failing again keeps one dead letter with a stable id.
	first := diagnostics.DeadLetters()
	_ = bus.Publish(ctx, evt)
	again := diagnostics.DeadLetters()
	if len(first) != 1 || len(again) != 1 || first[0].ID != again[0].ID || again[0].SubscriptionName != "shipments.order-stock-reserved" {
		t.Fatalf("expected one stable dead letter, got %+v then %+v", first, again)
	}

	if diagnostics.ReplayDeadLetter(ctx, uuid.New()) {
		t.Fatal("replaying an unknown id must report false")
	}
	failing.Store(false)
	if !diagnostics.ReplayDeadLetter(ctx, again[0].ID) {
		t.Fatal("expected the replay to find the dead letter")
	}
	if len(diagnostics.DeadLetters()) != 0 {
		t.Fatal("a successful replay must clear the dead letter")
	}
	if healthy.Load() != 2 {
		t.Fatalf("replay must only rerun the failed subscription, healthy ran %d times", healthy.Load())
	}
}

func TestSubscriptionsRejectDuplicatesEmptyNamesAndLateRegistration(t *testing.T) {
	expectPanic := func(name string, fn func()) {
		t.Helper()
		defer func() {
			if recover() == nil {
				t.Errorf("%s: expected a panic", name)
			}
		}()
		fn()
	}
	noop := func(context.Context, stockReserved) error { return nil }

	subs := eventbus.NewSubscriptions()
	eventbus.Subscribe(subs, "orders.order-stock-reserved", "H", noop)
	expectPanic("duplicate", func() { eventbus.Subscribe(subs, "ORDERS.order-stock-reserved", "H", noop) })
	expectPanic("empty name", func() { eventbus.Subscribe(subs, " ", "H", noop) })
	_ = subs.All()
	expectPanic("after freeze", func() { eventbus.Subscribe(subs, "late", "H", noop) })
	if subs.ByName("orders.order-stock-reserved") == nil || subs.ByName("missing") != nil {
		t.Fatal("ByName must find registered subscriptions only")
	}
}

func TestSubscriptionDecodesBrokerBodiesIntoTheEventType(t *testing.T) {
	subs := eventbus.NewSubscriptions()
	var got stockReserved
	eventbus.Subscribe(subs, "orders.order-stock-reserved", "H", func(_ context.Context, evt stockReserved) error {
		got = evt
		return nil
	})
	sub := subs.ByName("orders.order-stock-reserved")
	evt, err := sub.Decode([]byte(`{"id":"6f1c3f1e-0b7c-4a59-9b55-1f5d2f9b4c10","occurredOnUtc":"2026-12-06T10:00:00Z","orderId":"0b0a8f6c-7f46-4a37-8e1d-2d8f5ef7e8a1"}`))
	if err != nil {
		t.Fatal(err)
	}
	if err := sub.Handle(context.Background(), evt); err != nil || got.OrderID.String() != "0b0a8f6c-7f46-4a37-8e1d-2d8f5ef7e8a1" {
		t.Fatalf("decoded event did not reach the handler: %+v (%v)", got, err)
	}
	if _, err := sub.Decode([]byte(`not json`)); err == nil {
		t.Fatal("expected a decode error")
	}
	if err := sub.Handle(context.Background(), userRegistered{}); err == nil {
		t.Fatal("expected a type mismatch error")
	}
}

func TestCancellationStopsRetriesAndWaiting(t *testing.T) {
	subs := eventbus.NewSubscriptions()
	eventbus.Subscribe(subs, "orders.order-stock-reserved", "H", func(context.Context, stockReserved) error {
		return errors.New("always fails")
	})
	dispatcher := eventbus.NewDispatcher(eventbus.Options{MaxDeliveryAttempts: 5, InitialRetryDelayMs: 1000}, nil)
	bus := eventbus.NewInMemoryBus(subs, dispatcher, nil)
	diagnostics := eventbus.NewDiagnostics(bus, subs, dispatcher)

	ctx, cancel := context.WithCancel(context.Background())
	bus.Start(ctx)
	time.AfterFunc(50*time.Millisecond, cancel)
	if err := bus.Publish(ctx, newEvent()); err == nil {
		t.Fatal("expected cancellation to abort the publish")
	}
	if diagnostics.WaitForIdle(ctx, time.Second) {
		t.Fatal("WaitForIdle must report false on a cancelled context")
	}
}

func TestNewSelectsTheConfiguredTransport(t *testing.T) {
	subs := eventbus.NewSubscriptions()
	dispatcher := eventbus.NewDispatcher(eventbus.Options{}, nil)
	for transport, want := range map[string]string{"InMemory": "in-memory", "RabbitMq": "rabbitmq"} {
		bus, err := eventbus.New(configWithTransport(transport), subs, dispatcher, nil)
		if err != nil || bus.TransportName() != want {
			t.Fatalf("%s: got %v (%v)", transport, bus, err)
		}
	}
	if _, err := eventbus.New(configWithTransport("Kafka"), subs, dispatcher, nil); err == nil {
		t.Fatal("expected an unknown transport to fail")
	}
}

func TestRabbitMQBusWithoutBrokerFailsPublishAndReportsLocalPending(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	subs := eventbus.NewSubscriptions()
	eventbus.Subscribe(subs, "offline.ok", "OkHandler", func(context.Context, stockReserved) error { return nil })
	dispatcher := eventbus.NewDispatcher(fastOptions(), nil)
	// Port 1 refuses connections, so the supervisor keeps retrying in the background.
	bus := eventbus.NewRabbitMQBus(eventbus.RabbitMQOptions{URL: "amqp://guest:guest@127.0.0.1:1/", Exchange: "offline-events"}, subs, dispatcher, nil)
	bus.Start(ctx)
	bus.Start(ctx) // idempotent

	if err := bus.Publish(ctx, nil); err == nil {
		t.Fatal("expected a nil event to be rejected")
	}
	publishCtx, publishCancel := context.WithTimeout(ctx, 300*time.Millisecond)
	defer publishCancel()
	if err := bus.Publish(publishCtx, newEvent()); err == nil {
		t.Fatal("expected publish to fail while RabbitMQ is unreachable")
	}
	if pending := bus.PendingCount(ctx, "offline.ok"); pending != 0 {
		t.Fatalf("pending = %d, want 0 without a broker", pending)
	}
	if pending := bus.PendingCount(ctx, "unknown"); pending != 0 {
		t.Fatalf("pending for an unknown subscription = %d, want 0", pending)
	}
}

// RabbitMQ round trip: needs a broker, e.g. APP_TEST_RABBITMQ_URL=amqp://guest:guest@localhost:5672/.
func TestRabbitMQBusDeliversAndDeadLetters(t *testing.T) {
	url := os.Getenv("APP_TEST_RABBITMQ_URL")
	if url == "" {
		t.Skip("APP_TEST_RABBITMQ_URL not set")
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	prefix := "go-test-" + strings.ReplaceAll(uuid.NewString()[:8], "-", "")
	subs := eventbus.NewSubscriptions()
	delivered := make(chan uuid.UUID, 4)
	eventbus.Subscribe(subs, prefix+".ok", "OkHandler", func(_ context.Context, evt stockReserved) error {
		delivered <- evt.ID
		return nil
	})
	eventbus.Subscribe(subs, prefix+".fails", "FailingHandler", func(context.Context, stockReserved) error {
		return errors.New("always fails")
	})

	dispatcher := eventbus.NewDispatcher(fastOptions(), nil)
	bus := eventbus.NewRabbitMQBus(eventbus.RabbitMQOptions{URL: url, Exchange: prefix + "-events"}, subs, dispatcher, nil)
	diagnostics := eventbus.NewDiagnostics(bus, subs, dispatcher)
	bus.Start(ctx)

	evt := newEvent()
	deadline := time.Now().Add(15 * time.Second)
	for {
		err := bus.Publish(ctx, evt)
		if err == nil {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("publish never succeeded: %v", err)
		}
		time.Sleep(200 * time.Millisecond)
	}

	select {
	case id := <-delivered:
		if id != evt.ID {
			t.Fatalf("delivered the wrong event: %s", id)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("the healthy subscription never received the event")
	}
	if !diagnostics.WaitForIdle(ctx, 10*time.Second) {
		t.Fatal("timed out waiting for idle")
	}
	snap := diagnostics.Snapshot(ctx)
	if snap.Transport != "rabbitmq" || snap.TotalDelivered != 1 || snap.TotalDeadLettered != 1 {
		t.Fatalf("unexpected snapshot: %+v", snap)
	}
	if dl := diagnostics.DeadLetters(); len(dl) != 1 || dl[0].SubscriptionName != prefix+".fails" {
		t.Fatalf("expected one dead letter for the failing subscription, got %+v", dl)
	}
}
