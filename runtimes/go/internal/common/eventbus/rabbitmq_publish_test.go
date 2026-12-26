package eventbus

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"
	amqp "github.com/rabbitmq/amqp091-go"
)

type publishProbe struct {
	ID       uuid.UUID
	Occurred time.Time
}

func (e publishProbe) EventID() uuid.UUID       { return e.ID }
func (e publishProbe) OccurredOnUTC() time.Time { return e.Occurred }
func (publishProbe) EventTypeName() string      { return "PublishProbeIntegrationEvent" }

func TestRabbitMQPublishRejectsInvalidPayloadBeforeWaitingForTheBroker(t *testing.T) {
	bus := NewRabbitMQBus(RabbitMQOptions{}, NewSubscriptions(), NewDispatcher(Options{}, nil), nil)
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	event := publishProbe{uuid.New(), time.Date(10000, 1, 1, 0, 0, 0, 0, time.UTC)}
	var marshalErr *json.MarshalerError
	if err := bus.Publish(ctx, event); !errors.As(err, &marshalErr) {
		t.Fatalf("expected the invalid timestamp to fail serialization, got %v", err)
	}
}

func TestRabbitMQOnlyAcceptsPublishesAfterTheWholeTopologyIsReady(t *testing.T) {
	url := os.Getenv("APP_TEST_RABBITMQ_URL")
	if url == "" {
		t.Skip("APP_TEST_RABBITMQ_URL not set")
	}
	conn, err := amqp.Dial(url)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	ch, err := conn.Channel()
	if err != nil {
		t.Fatal(err)
	}
	exchange := "go-test-" + uuid.NewString()
	queue := exchange + ".probe"
	subs := NewSubscriptions()
	Subscribe(subs, queue, "Probe", func(context.Context, publishProbe) error { return nil })
	bus := NewRabbitMQBus(RabbitMQOptions{URL: url, Exchange: exchange}, subs, NewDispatcher(Options{}, nil), nil)
	dead := bus.deadLetterExchange()
	defer ch.ExchangeDelete(exchange, false, false)
	defer ch.ExchangeDelete(dead, false, false)
	defer ch.QueueDelete(queue, false, false, false)
	defer ch.QueueDelete(queue+".dead-letter", false, false, false)

	// A previous deployment left incompatible declarations. Fix one at a time and retry.
	if err := ch.ExchangeDeclare(dead, amqp.ExchangeFanout, true, false, false, false, nil); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{queue + ".dead-letter", queue} {
		if _, err := ch.QueueDeclare(name, true, false, false, false, amqp.Table{"x-message-ttl": int32(60000)}); err != nil {
			t.Fatal(err)
		}
	}
	for _, name := range []string{dead, queue + ".dead-letter", queue} {
		connected, err := bus.connect()
		if err == nil {
			connected.Close()
			t.Fatalf("connection succeeded with incompatible %s", name)
		}
		var brokerErr *amqp.Error
		if !errors.As(err, &brokerErr) || brokerErr.Code != amqp.PreconditionFailed || !strings.Contains(brokerErr.Reason, name) {
			t.Fatalf("expected a declaration conflict on %s, got %v", name, err)
		}
		if err := bus.waitConnected(t.Context(), 0); !errors.Is(err, ErrNotConnected) {
			t.Fatalf("publisher exposed with incomplete topology: %v", err)
		}
		if name == dead {
			err = ch.ExchangeDelete(name, false, false)
		} else {
			_, err = ch.QueueDelete(name, false, false, false)
		}
		if err != nil {
			t.Fatal(err)
		}
	}
	ready, err := bus.connect()
	if err != nil {
		t.Fatal(err)
	}
	defer ready.Close()
	event := publishProbe{uuid.New(), time.Now().UTC()}
	if err := bus.Publish(t.Context(), event); err != nil {
		t.Fatal(err)
	}
	if d, ok, err := ch.Get(queue, true); err != nil || !ok || d.MessageId != event.ID.String() {
		t.Fatalf("missing delivery after fixing the topology: %t, %v", ok, err)
	}
}

// Stop one broker reply at the socket, after the publish is on the wire but before its confirm.
type gatedBrokerConn struct {
	net.Conn
	pause  atomic.Bool
	paused chan struct{}
	resume chan struct{}
}

func (c *gatedBrokerConn) Read(buf []byte) (int, error) {
	n, err := c.Conn.Read(buf)
	if n > 0 && c.pause.CompareAndSwap(true, false) {
		close(c.paused)
		<-c.resume
	}
	return n, err
}

func TestRabbitMQCancelledPublishKeepsItsReturnSlotUntilConfirmed(t *testing.T) {
	url := os.Getenv("APP_TEST_RABBITMQ_URL")
	if url == "" {
		t.Skip("APP_TEST_RABBITMQ_URL not set")
	}
	gate := &gatedBrokerConn{paused: make(chan struct{}), resume: make(chan struct{})}
	conn, err := amqp.DialConfig(url, amqp.Config{Dial: func(network, addr string) (net.Conn, error) {
		sock, err := amqp.DefaultDial(10*time.Second)(network, addr)
		if err != nil {
			return nil, err
		}
		gate.Conn = sock
		return gate, nil
	}})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	ch, err := conn.Channel()
	if err != nil {
		t.Fatal(err)
	}
	if err := ch.Confirm(false); err != nil {
		t.Fatal(err)
	}
	exchange := "go-test-" + uuid.NewString()
	if err := ch.ExchangeDeclare(exchange, amqp.ExchangeTopic, false, false, false, false, nil); err != nil {
		t.Fatal(err)
	}
	defer ch.ExchangeDelete(exchange, false, false)
	defer func() {
		select {
		case <-gate.resume:
		default:
			close(gate.resume)
		}
	}()

	subs := NewSubscriptions()
	Subscribe(subs, exchange+".probe", "Probe", func(context.Context, publishProbe) error { return nil })
	bus := NewRabbitMQBus(RabbitMQOptions{Exchange: exchange}, subs, NewDispatcher(Options{}, nil), nil)
	// With no binding the broker returns the message before its confirm. One slot makes a leak visible.
	publisher := &rabbitPublisher{
		Channel: ch, returns: ch.NotifyReturn(make(chan amqp.Return, 1)),
		slots: make(chan struct{}, 1), unrouted: make(map[string]bool),
	}
	bus.publish = publisher
	event := publishProbe{uuid.New(), time.Now().UTC()}
	ctx, stop := context.WithTimeout(t.Context(), 10*time.Second)
	defer stop()
	first, cancel := context.WithCancel(ctx)
	defer cancel()
	result := make(chan error, 1)
	gate.pause.Store(true)
	go func() { result <- bus.Publish(first, event) }()
	select {
	case <-gate.paused:
	case <-ctx.Done():
		t.Fatal("broker did not answer the publish")
	}
	cancel()
	select {
	case err := <-result:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("expected cancellation while awaiting the confirm, got %v", err)
		}
	case <-ctx.Done():
		t.Fatal("publish waited for a confirm after cancellation")
	}
	if len(publisher.slots) != 1 {
		t.Fatal("the broker can still return the cancelled publish, so its slot must stay reserved")
	}
	if err := bus.Publish(first, event); !errors.Is(err, context.Canceled) {
		t.Fatalf("cancelled caller waited for a free slot: %v", err)
	}
	close(gate.resume)
	if err := bus.Publish(ctx, event); err == nil || !strings.Contains(err.Error(), "could not route") {
		t.Fatalf("expected a separate return on retry, got %v", err)
	}
	if len(publisher.slots) != 0 || len(publisher.unrouted) != 0 {
		t.Fatal("the publisher kept a slot or a return after both confirms")
	}
}
