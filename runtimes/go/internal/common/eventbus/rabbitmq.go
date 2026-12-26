package eventbus

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/google/uuid"
	amqp "github.com/rabbitmq/amqp091-go"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
)

// ErrNotConnected means the broker is unreachable right now.
var ErrNotConnected = errors.New("RabbitMQ is not connected")

// RabbitMQOptions configures the broker connection.
type RabbitMQOptions struct {
	URL      string
	Exchange string
}

// RabbitMQ returns an unroutable mandatory message before confirming it. Reserve a buffer
// slot per in-flight publish so the client never drops a return, even when callers cancel.
type rabbitPublisher struct {
	*amqp.Channel
	returns  <-chan amqp.Return
	slots    chan struct{}
	mu       sync.Mutex
	unrouted map[string]bool
}

func (p *rabbitPublisher) wasReturned(id string) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	// The broker can confirm concurrent publishes in any order. Keep other callers' returns.
	for range len(p.returns) {
		p.unrouted[(<-p.returns).CorrelationId] = true
	}
	returned := p.unrouted[id]
	delete(p.unrouted, id)
	<-p.slots
	return returned
}

// RabbitMQBus publishes to a durable topic exchange (routing key = topic) and consumes one durable
// queue per subscription with prefetch = ConsumerConcurrency. Failed deliveries are nacked into a
// per-subscription dead-letter queue.
type RabbitMQBus struct {
	opts       RabbitMQOptions
	subs       *Subscriptions
	dispatcher *Dispatcher
	tracer     *common.Telemetry

	// mu guards only the two pointers below and is never held during a broker call.
	mu      sync.Mutex
	conn    *amqp.Connection
	publish *rabbitPublisher

	// inspectMu serializes the queue depth checks, which share one channel.
	inspectMu sync.Mutex
	inspect   *amqp.Channel

	unacked map[string]*atomic.Int64

	startOnce sync.Once
}

func NewRabbitMQBus(opts RabbitMQOptions, subs *Subscriptions, dispatcher *Dispatcher, tracer *common.Telemetry) *RabbitMQBus {
	return &RabbitMQBus{opts: opts, subs: subs, dispatcher: dispatcher, tracer: tracer, unacked: make(map[string]*atomic.Int64)}
}

func (b *RabbitMQBus) TransportName() string { return "rabbitmq" }

func (b *RabbitMQBus) deadLetterExchange() string { return b.opts.Exchange + ".dead-letter" }

// Start connects in the background, declares the topology and keeps the consumers running across reconnects.
func (b *RabbitMQBus) Start(ctx context.Context) {
	b.startOnce.Do(func() {
		for _, sub := range b.subs.All() {
			b.unacked[sub.Name] = &atomic.Int64{}
		}
		go b.supervise(ctx)
	})
}

func (b *RabbitMQBus) supervise(ctx context.Context) {
	// Every failure waits 2s before the next attempt, so a broker that keeps refusing is not hammered.
	const retryDelay = 2 * time.Second
	for ctx.Err() == nil {
		conn, err := b.connect()
		if err != nil {
			slog.WarnContext(ctx, "RabbitMQ is unreachable; retrying in 2s", "error", err)
			if !sleep(ctx, retryDelay) {
				return
			}
			continue
		}

		closed := conn.NotifyClose(make(chan *amqp.Error, 1))
		consuming := true
		for _, sub := range b.subs.All() {
			if err := b.consume(ctx, conn, sub); err != nil {
				slog.ErrorContext(ctx, "RabbitMQ consumer failed to start; retrying in 2s", "subscription", sub.Name, "error", err)
				_ = conn.Close()
				consuming = false
				break
			}
		}
		if consuming {
			slog.InfoContext(ctx, "RabbitMQ event bus consuming", "subscriptions", len(b.subs.All()), "exchange", b.opts.Exchange)
		}

		select {
		case <-ctx.Done():
			_ = conn.Close()
			return
		case err := <-closed:
			slog.WarnContext(ctx, "RabbitMQ connection closed; reconnecting in 2s", "error", err)
		}
		if !sleep(ctx, retryDelay) {
			return
		}
	}
}

func (b *RabbitMQBus) connect() (*amqp.Connection, error) {
	conn, err := amqp.DialConfig(b.opts.URL, amqp.Config{
		Properties: amqp.Table{"connection_name": "modular-monolith"},
		Dial:       amqp.DefaultDial(10 * time.Second),
	})
	if err != nil {
		return nil, err
	}
	publish, err := conn.Channel()
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	if err := publish.Confirm(false); err != nil {
		_ = conn.Close()
		return nil, err
	}
	// Publish only after every subscription queue exists, so no event is routed to nowhere.
	if err := b.declareTopology(publish); err != nil {
		_ = conn.Close()
		return nil, err
	}
	// The broker can close one channel and keep the connection. Closing the connection too makes supervise
	// reconnect and declare the topology again.
	publishClosed := publish.NotifyClose(make(chan *amqp.Error, 1))
	go func() {
		if err := <-publishClosed; err != nil {
			slog.Warn("RabbitMQ publish channel closed", "error", err)
		}
		_ = conn.Close()
	}()

	const maxInFlight = 1024
	publisher := &rabbitPublisher{
		Channel:  publish,
		returns:  publish.NotifyReturn(make(chan amqp.Return, maxInFlight)),
		slots:    make(chan struct{}, maxInFlight),
		unrouted: make(map[string]bool),
	}
	b.mu.Lock()
	b.conn, b.publish = conn, publisher
	b.mu.Unlock()
	return conn, nil
}

func (b *RabbitMQBus) declareTopology(ch *amqp.Channel) error {
	if err := ch.ExchangeDeclare(b.opts.Exchange, amqp.ExchangeTopic, true, false, false, false, nil); err != nil {
		return err
	}
	if err := ch.ExchangeDeclare(b.deadLetterExchange(), amqp.ExchangeDirect, true, false, false, false, nil); err != nil {
		return err
	}
	for _, sub := range b.subs.All() {
		deadLetterQueue := sub.Name + ".dead-letter"
		if _, err := ch.QueueDeclare(deadLetterQueue, true, false, false, false, nil); err != nil {
			return err
		}
		if err := ch.QueueBind(deadLetterQueue, sub.Name, b.deadLetterExchange(), false, nil); err != nil {
			return err
		}
		args := amqp.Table{"x-dead-letter-exchange": b.deadLetterExchange(), "x-dead-letter-routing-key": sub.Name}
		if _, err := ch.QueueDeclare(sub.Name, true, false, false, false, args); err != nil {
			return err
		}
		if err := ch.QueueBind(sub.Name, sub.TopicName, b.opts.Exchange, false, nil); err != nil {
			return err
		}
	}
	return nil
}

func (b *RabbitMQBus) consume(ctx context.Context, conn *amqp.Connection, sub *Subscription) error {
	ch, err := conn.Channel()
	if err != nil {
		return err
	}
	concurrency := b.dispatcher.opts.ConsumerConcurrency
	if err := ch.Qos(concurrency, 0, false); err != nil {
		return err
	}
	deliveries, err := ch.Consume(sub.Name, "", false, false, false, false, nil)
	if err != nil {
		return err
	}
	// The broker hands out at most prefetch unacked deliveries, one per handler goroutine; each is
	// acked on its own once its handler commits. The client serializes the frames of one channel.
	for range concurrency {
		go func() {
			for d := range deliveries {
				b.handle(ctx, sub, d)
			}
			// The broker cancelled this consumer or closed its channel: reconnect, see connect.
			if ctx.Err() == nil && !conn.IsClosed() {
				slog.WarnContext(ctx, "RabbitMQ consumer stopped", "subscription", sub.Name)
				_ = conn.Close()
			}
		}()
	}
	return nil
}

func (b *RabbitMQBus) handle(ctx context.Context, sub *Subscription, d amqp.Delivery) {
	unacked := b.unacked[sub.Name]
	unacked.Add(1)
	defer unacked.Add(-1)

	delivered := false
	evt, err := sub.Decode(d.Body)
	if err != nil {
		slog.ErrorContext(ctx, "unreadable message; dead-lettered", "subscription", sub.Name, "error", err)
	} else {
		traceParent, _ := d.Headers["traceparent"].(string)
		traceParent = strings.TrimSpace(traceParent)
		if _, _, valid := common.ParseW3CTraceParent(traceParent); !valid {
			traceParent = ""
		}
		delivered = b.dispatcher.Deliver(ctx, sub, evt, traceParent, b.TransportName())
	}

	if !delivered && ctx.Err() != nil {
		// Shutting down, not a failed delivery: leave it unacked so the broker hands it out again
		// instead of moving it to the dead-letter queue.
		return
	}
	if delivered {
		err = d.Ack(false)
	} else {
		err = d.Nack(false, false)
	}
	if err != nil {
		slog.WarnContext(ctx, "RabbitMQ acknowledgement failed; the broker will redeliver", "subscription", sub.Name, "error", err)
	}
}

// Publish waits for the broker's publisher confirm, so an error leaves the outbox row pending.
func (b *RabbitMQBus) Publish(ctx context.Context, evt IntegrationEvent) (err error) {
	if evt == nil {
		return errors.New("integration event must not be nil")
	}
	topic := BuildTopicName(evt.EventTypeName())
	b.dispatcher.recordPublished(topic)

	traceParent, finish := startPublishSpan(ctx, b.tracer, b.TransportName(), topic, evt)
	defer func() { finish(err) }()
	body, err := json.Marshal(evt)
	if err != nil {
		return err
	}
	msg := amqp.Publishing{
		MessageId:    evt.EventID().String(),
		Type:         topic,
		ContentType:  "application/json",
		DeliveryMode: amqp.Persistent,
		Timestamp:    time.Now().UTC(),
		Headers:      amqp.Table{"traceparent": traceParent},
		Body:         body,
	}

	if err := b.waitConnected(ctx, 10*time.Second); err != nil {
		return err
	}
	// The lock only guards the channel pointer against a reconnect. The client serializes concurrent
	// publishes on the channel and matches each confirm to its publish, so the outbox workers do not
	// wait for one another's broker round trip.
	b.mu.Lock()
	publish := b.publish
	b.mu.Unlock()
	if publish == nil || publish.IsClosed() {
		return ErrNotConnected
	}
	mandatory := len(b.subs.ForTopic(topic)) != 0
	if mandatory {
		select {
		case publish.slots <- struct{}{}:
		case <-ctx.Done():
			return ctx.Err()
		}
		// Distinguish simultaneous retries of the same event.
		msg.CorrelationId = uuid.NewString()
	}
	confirm, err := publish.PublishWithDeferredConfirmWithContext(ctx, b.opts.Exchange, topic, mandatory, false, msg)
	if err != nil {
		if mandatory {
			<-publish.slots
		}
		return err
	}
	acked, err := confirm.WaitContext(ctx)
	if err != nil {
		if mandatory {
			// Cancellation does not cancel a publish already on the wire.
			go func() {
				confirm.Wait()
				publish.wasReturned(msg.CorrelationId)
			}()
		}
		return err
	}
	if mandatory && publish.wasReturned(msg.CorrelationId) {
		return fmt.Errorf("RabbitMQ could not route event %s to %s", evt.EventID(), topic)
	}
	if !acked {
		return fmt.Errorf("RabbitMQ rejected event %s", evt.EventID())
	}
	return nil
}

// waitConnected gives a starting or reconnecting bus a moment before a publish fails.
func (b *RabbitMQBus) waitConnected(ctx context.Context, timeout time.Duration) error {
	deadline := time.Now().Add(timeout)
	for {
		b.mu.Lock()
		connected := b.publish != nil && !b.publish.IsClosed()
		b.mu.Unlock()
		if connected {
			return nil
		}
		if time.Now().After(deadline) {
			return ErrNotConnected
		}
		if !sleep(ctx, 100*time.Millisecond) {
			return ctx.Err()
		}
	}
}

// PendingCount is the subscription queue's ready messages plus the ones this process holds unacked.
func (b *RabbitMQBus) PendingCount(_ context.Context, subscription string) int {
	pending := 0
	if counter, ok := b.unacked[subscription]; ok {
		pending = int(counter.Load())
	}

	return pending + b.queueDepth(subscription)
}

// queueDepth is the queue's ready messages, or zero while the broker is unreachable.
func (b *RabbitMQBus) queueDepth(name string) int {
	b.mu.Lock()
	conn := b.conn
	b.mu.Unlock()
	if conn == nil || conn.IsClosed() {
		return 0
	}

	b.inspectMu.Lock()
	defer b.inspectMu.Unlock()
	// The broker closes the channel when it is asked about a missing queue.
	if b.inspect == nil || b.inspect.IsClosed() {
		inspect, err := conn.Channel()
		if err != nil {
			return 0
		}
		b.inspect = inspect
	}
	queue, err := b.inspect.QueueDeclarePassive(name, true, false, false, false, nil)
	if err != nil {
		return 0
	}
	return queue.Messages
}

func (b *RabbitMQBus) DeadLetterCount(_ context.Context, subscription string) int {
	return b.queueDepth(subscription + ".dead-letter")
}

// Redrive publishes each dead letter to the subscription's own queue (not to its topic, which would reach
// every subscriber) and acks it once the broker has the copy. If anything fails in between, the message is
// still in the dead-letter queue; at worst it is delivered twice, which the inbox ignores.
func (b *RabbitMQBus) Redrive(ctx context.Context, subscription string) (int, error) {
	b.mu.Lock()
	conn := b.conn
	b.mu.Unlock()
	if conn == nil || conn.IsClosed() {
		return 0, ErrNotConnected
	}
	ch, err := conn.Channel()
	if err != nil {
		return 0, err
	}
	defer func() { _ = ch.Close() }()
	if err := ch.Confirm(false); err != nil {
		return 0, err
	}

	source := subscription + ".dead-letter"
	queue, err := ch.QueueDeclarePassive(source, true, false, false, false, nil)
	if err != nil {
		return 0, err
	}
	// With no copies to route, still report a missing destination.
	if queue.Messages == 0 {
		_, err := ch.QueueDeclarePassive(subscription, true, false, false, false, nil)
		return 0, err
	}
	returns := ch.NotifyReturn(make(chan amqp.Return, 1))
	moved := 0
	// Only what is there now: a message that fails again comes back to this queue.
	for range queue.Messages {
		d, ok, err := ch.Get(source, false)
		if err != nil {
			return moved, err
		}
		if !ok {
			break
		}
		headers := amqp.Table{}
		if traceParent, ok := d.Headers["traceparent"]; ok {
			headers["traceparent"] = traceParent
		}
		confirm, err := ch.PublishWithDeferredConfirmWithContext(ctx, "", subscription, true, false, amqp.Publishing{
			MessageId:    d.MessageId,
			Type:         d.Type,
			ContentType:  d.ContentType,
			DeliveryMode: amqp.Persistent,
			Timestamp:    d.Timestamp,
			Headers:      headers,
			Body:         d.Body,
		})
		if err != nil {
			return moved, err
		}
		acked, err := confirm.WaitContext(ctx)
		if err != nil {
			return moved, err
		}
		if !acked {
			return moved, fmt.Errorf("RabbitMQ rejected dead letter %s", d.MessageId)
		}
		// A mandatory publish can be returned and then confirmed. This channel has only one
		// outstanding copy, so any return was queued before its confirm and belongs to it.
		select {
		case returned, ok := <-returns:
			if !ok {
				return moved, amqp.ErrClosed
			}
			return moved, fmt.Errorf("RabbitMQ could not route dead letter to %s: %s", subscription, returned.ReplyText)
		default:
		}
		if err := d.Ack(false); err != nil {
			return moved, err
		}
		moved++
	}
	return moved, nil
}
