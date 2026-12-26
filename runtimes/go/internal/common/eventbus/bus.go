package eventbus

import (
	"context"
	"fmt"
	"time"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
)

// Bus publishes integration events to topic subscriptions. It has two transports:
// InMemoryBus (bounded Go channels) and RabbitMQBus (durable broker queues).
type Bus interface {
	Publish(ctx context.Context, evt IntegrationEvent) error
	TransportName() string
	PendingCount(ctx context.Context, subscription string) int
	// DeadLetterCount is how many messages wait in the subscription's broker dead-letter queue.
	DeadLetterCount(ctx context.Context, subscription string) int
	// Redrive moves the messages in the subscription's broker dead-letter queue back to its queue and
	// returns how many it moved. The in-memory transport has no such queue.
	Redrive(ctx context.Context, subscription string) (int, error)
	Start(ctx context.Context)
}

// New builds the transport selected by EventBus__Transport.
func New(cfg common.Config, subs *Subscriptions, dispatcher *Dispatcher, tracer *common.Telemetry) (Bus, error) {
	switch cfg.EventBusTransport {
	case "", "InMemory":
		return NewInMemoryBus(subs, dispatcher, tracer), nil
	case "RabbitMq":
		return NewRabbitMQBus(RabbitMQOptions{URL: cfg.RabbitMQURL, Exchange: cfg.RabbitMQExchange}, subs, dispatcher, tracer), nil
	default:
		return nil, fmt.Errorf("unknown event bus transport %q", cfg.EventBusTransport)
	}
}

// The consumer needs its parent's ID before delivery, but only the receipt or broker confirm
// tells us how long the publish took and whether it succeeded.
func startPublishSpan(ctx context.Context, tracer *common.Telemetry, transport, topic string, evt IntegrationEvent) (string, func(error)) {
	parent := common.TraceParentFromContext(ctx)
	_, _, _, traceParent := common.GenerateChildOrRootTraceParent(parent)
	start := time.Now().UTC()
	return traceParent, func(err error) {
		if !tracer.Exporting() {
			return
		}
		message := ""
		if err != nil {
			message = err.Error()
		}
		tracer.RecordSpanAs(traceParent, "publish "+topic, common.SpanKindProducer, parent, start, time.Now().UTC(), map[string]string{
			"messaging.system":           transport,
			"messaging.destination.name": topic,
			"messaging.message.id":       evt.EventID().String(),
		}, message)
	}
}
