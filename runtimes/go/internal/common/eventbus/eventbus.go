package eventbus

import (
	"context"
	"fmt"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
)

// Options configures bounded channel capacity and retry/dead-letter behavior.
type Options struct {
	ChannelCapacity     int
	MaxDeliveryAttempts int
	InitialRetryDelayMs int
}

func DefaultOptions() Options {
	return Options{
		ChannelCapacity:     1024,
		MaxDeliveryAttempts: 3,
		InitialRetryDelayMs: 75,
	}
}

// IntegrationEventEnvelope wraps an integration event routed to a subscriber's bounded channel.
type IntegrationEventEnvelope struct {
	receipt        chan error
	Event          application.IntegrationEvent
	TopicName      string
	TraceParent    string
	PublishedAtUTC time.Time
}

// HandlerFunc processes an integration event inside a subscriber's consumer goroutine.
type HandlerFunc func(ctx context.Context, evt application.IntegrationEvent) error

// TopicSubscriptionTelemetry reports live metrics for a single (topic, subscription) channel.
type TopicSubscriptionTelemetry struct {
	TopicName         string `json:"topicName"`
	EventTypeName     string `json:"eventTypeName"`
	SubscriptionName  string `json:"subscriptionName"`
	HandlerTypeName   string `json:"handlerTypeName"`
	PendingMessages   int    `json:"pendingMessages"`
	DeliveredCount    int64  `json:"deliveredCount"`
	RetriedCount      int64  `json:"retriedCount"`
	DeadLetteredCount int64  `json:"deadLetteredCount"`
}

// DeadLetterItem represents an event delivery that exhausted all retry attempts on one subscription.
type DeadLetterItem struct {
	ID               string `json:"id"`
	EventID          string `json:"eventId"`
	TopicName        string `json:"topicName"`
	SubscriptionName string `json:"subscriptionName"`
	ErrorMessage     string `json:"errorMessage"`
	Attempts         int    `json:"attempts"`
	FailedAtUTC      string `json:"failedAtUtc"`
	failedTime       time.Time
}

// Snapshot represents the full point-in-time telemetry snapshot of the EventBus.
type Snapshot struct {
	TotalPublished    int64                        `json:"totalPublished"`
	TotalDelivered    int64                        `json:"totalDelivered"`
	TotalRetried      int64                        `json:"totalRetried"`
	TotalDeadLettered int64                        `json:"totalDeadLettered"`
	ActiveInFlight    int64                        `json:"activeInFlight"`
	Subscriptions     []TopicSubscriptionTelemetry `json:"subscriptions"`
	DeadLetters       []DeadLetterItem             `json:"deadLetters"`
}

// SubscriptionChannel owns a dedicated buffered Go channel for one (topic, subscriptionName) pair.
type SubscriptionChannel struct {
	EventTypeName    string
	TopicName        string
	SubscriptionName string
	HandlerTypeName  string
	Handler          HandlerFunc
	Ch               chan IntegrationEventEnvelope

	deliveredCount    atomic.Int64
	retriedCount      atomic.Int64
	deadLetteredCount atomic.Int64
}

func newSubscriptionChannel(eventTypeName, topicName, subscriptionName, handlerTypeName string, capacity int, handler HandlerFunc) *SubscriptionChannel {
	if capacity < 16 {
		capacity = 16
	}
	return &SubscriptionChannel{
		EventTypeName:    eventTypeName,
		TopicName:        topicName,
		SubscriptionName: subscriptionName,
		HandlerTypeName:  handlerTypeName,
		Handler:          handler,
		Ch:               make(chan IntegrationEventEnvelope, capacity),
	}
}

type descriptor struct {
	eventTypeName    string
	topicName        string
	subscriptionName string
	handlerTypeName  string
	handler          HandlerFunc
}

// TopicSubscriptionRegistry collects topic subscriptions during startup and freezes an O(1) routing table.
type TopicSubscriptionRegistry struct {
	mu          sync.Mutex
	descriptors []descriptor
	frozen      bool
	routes      map[string][]*SubscriptionChannel
	allChannels []*SubscriptionChannel
}

func NewRegistry() *TopicSubscriptionRegistry {
	return &TopicSubscriptionRegistry{}
}

// BuildTopicName delegates to the canonical PascalCase -> kebab-case topic builder.
func BuildTopicName(eventTypeName string) string {
	return application.BuildTopicName(eventTypeName)
}

// Subscribe registers a dedicated subscription handler for an integration event type.
// Panics if called after Freeze() to guarantee immutable O(1) routing at runtime.
func (r *TopicSubscriptionRegistry) Subscribe(eventTypeName, subscriptionName, handlerTypeName string, handler HandlerFunc) {
	if strings.TrimSpace(subscriptionName) == "" {
		panic("subscriptionName must not be empty")
	}

	r.mu.Lock()
	defer r.mu.Unlock()

	if r.frozen {
		panic(fmt.Sprintf("cannot register subscription '%s' after EventBus routing table has been frozen", subscriptionName))
	}

	for _, existing := range r.descriptors {
		if existing.eventTypeName == eventTypeName && strings.EqualFold(existing.subscriptionName, subscriptionName) {
			return
		}
	}

	topic := BuildTopicName(eventTypeName)
	r.descriptors = append(r.descriptors, descriptor{
		eventTypeName:    eventTypeName,
		topicName:        topic,
		subscriptionName: subscriptionName,
		handlerTypeName:  handlerTypeName,
		handler:          handler,
	})
}

// Freeze builds the immutable O(1) topic routing map and allocates isolated buffered channels.
func (r *TopicSubscriptionRegistry) Freeze(channelCapacity int) []*SubscriptionChannel {
	r.mu.Lock()
	defer r.mu.Unlock()

	if r.frozen {
		return r.allChannels
	}

	routes := make(map[string][]*SubscriptionChannel)
	all := make([]*SubscriptionChannel, 0, len(r.descriptors))

	for _, d := range r.descriptors {
		ch := newSubscriptionChannel(d.eventTypeName, d.topicName, d.subscriptionName, d.handlerTypeName, channelCapacity, d.handler)
		routes[d.topicName] = append(routes[d.topicName], ch)
		all = append(all, ch)
	}

	r.routes = routes
	r.allChannels = all
	r.frozen = true
	return r.allChannels
}

type storedDeadLetter struct {
	item     DeadLetterItem
	target   *SubscriptionChannel
	envelope IntegrationEventEnvelope
}

// ChannelEventBus routes integration events in O(1) to isolated bounded Go channels per subscription.
type ChannelEventBus struct {
	registry *TopicSubscriptionRegistry
	opts     Options
	tracer   application.SpanRecorder

	totalPublished atomic.Int64
	activeInFlight atomic.Int64

	dlMu        sync.RWMutex
	deadLetters map[uuid.UUID]storedDeadLetter

	workersOnce sync.Once
	wg          sync.WaitGroup
}

func NewChannelEventBus(registry *TopicSubscriptionRegistry, opts Options, tracer application.SpanRecorder) *ChannelEventBus {
	if opts.ChannelCapacity < 16 {
		opts.ChannelCapacity = 16
	}
	if opts.MaxDeliveryAttempts < 1 {
		opts.MaxDeliveryAttempts = 1
	}
	if opts.InitialRetryDelayMs < 1 {
		opts.InitialRetryDelayMs = 1
	}
	return &ChannelEventBus{
		registry:    registry,
		opts:        opts,
		tracer:      tracer,
		deadLetters: make(map[uuid.UUID]storedDeadLetter),
	}
}

// Start freezes the routing map and launches one dedicated consumer goroutine per (topic, subscriptionName).
func (b *ChannelEventBus) Start(ctx context.Context) {
	b.workersOnce.Do(func() {
		channels := b.registry.Freeze(b.opts.ChannelCapacity)
		for _, sub := range channels {
			sub := sub
			b.wg.Add(1)
			go func() {
				defer b.wg.Done()
				b.runConsumer(ctx, sub)
			}()
		}
	})
}

func (b *ChannelEventBus) runConsumer(ctx context.Context, sub *SubscriptionChannel) {
	for {
		select {
		case <-ctx.Done():
			return
		case env, ok := <-sub.Ch:
			if !ok {
				return
			}
			err := b.deliverWithRetry(ctx, sub, env)
			if env.receipt != nil {
				env.receipt <- err
			}
		}
	}
}

func (b *ChannelEventBus) deliverWithRetry(ctx context.Context, sub *SubscriptionChannel, env IntegrationEventEnvelope) error {
	b.activeInFlight.Add(1)
	defer b.activeInFlight.Add(-1)

	maxAttempts := b.opts.MaxDeliveryAttempts
	baseDelay := time.Duration(b.opts.InitialRetryDelayMs) * time.Millisecond

	var lastErr error
	for attempt := 1; attempt <= maxAttempts; attempt++ {
		msgCtx := application.WithTraceParent(ctx, env.TraceParent)
		startUTC := time.Now().UTC()

		err := sub.Handler(msgCtx, env.Event)
		endUTC := time.Now().UTC()

		errStr := ""
		if err != nil {
			errStr = err.Error()
		}
		if b.tracer != nil {
			b.tracer.RecordSpan(
				fmt.Sprintf("consume %s", sub.SubscriptionName),
				application.SpanKindConsumer,
				env.TraceParent,
				startUTC,
				endUTC,
				map[string]string{
					"messaging.system":           "modular_monolith.go.channels",
					"messaging.destination.name": sub.TopicName,
					"messaging.subscription":     sub.SubscriptionName,
					"messaging.message.id":       env.Event.EventID().String(),
				},
				errStr,
			)
		}

		if err == nil {
			b.dlMu.Lock()
			delete(b.deadLetters, deliveryKey(env.Event.EventID(), sub.SubscriptionName))
			b.dlMu.Unlock()
			sub.deliveredCount.Add(1)
			return nil
		}

		lastErr = err
		if attempt < maxAttempts {
			sub.retriedCount.Add(1)
			backoff := baseDelay * time.Duration(1<<(attempt-1))
			select {
			case <-ctx.Done():
				return ctx.Err()
			case <-time.After(backoff):
			}
		}
	}

	sub.deadLetteredCount.Add(1)
	dlID := deliveryKey(env.Event.EventID(), sub.SubscriptionName)
	now := time.Now().UTC()
	item := DeadLetterItem{
		ID:               dlID.String(),
		EventID:          env.Event.EventID().String(),
		TopicName:        sub.TopicName,
		SubscriptionName: sub.SubscriptionName,
		ErrorMessage:     lastErr.Error(),
		Attempts:         maxAttempts,
		FailedAtUTC:      now.Format(time.RFC3339Nano),
		failedTime:       now,
	}

	b.dlMu.Lock()
	b.deadLetters[dlID] = storedDeadLetter{
		item:     item,
		target:   sub,
		envelope: env,
	}
	b.dlMu.Unlock()
	return lastErr
}

func deliveryKey(id uuid.UUID, subscription string) uuid.UUID {
	return uuid.NewSHA1(id, []byte(subscription))
}

// Publish routes an integration event in O(1) to every subscribed channel for its topic.
func (b *ChannelEventBus) Publish(ctx context.Context, evt application.IntegrationEvent) error {
	if evt == nil {
		return fmt.Errorf("integration event must not be nil")
	}

	b.registry.Freeze(b.opts.ChannelCapacity)
	topicName := BuildTopicName(evt.EventTypeName())
	b.totalPublished.Add(1)

	subs := b.registry.routes[topicName]
	if len(subs) == 0 {
		return nil
	}

	parentTP := application.TraceParentFromContext(ctx)
	pubStart := time.Now().UTC()
	outTP := parentTP
	if b.tracer != nil {
		outTP = b.tracer.RecordSpan(
			fmt.Sprintf("publish %s", topicName),
			application.SpanKindProducer,
			parentTP,
			pubStart,
			time.Now().UTC(),
			map[string]string{
				"messaging.system":                         "modular_monolith.go.channels",
				"messaging.destination.name":               topicName,
				"messaging.message.id":                     evt.EventID().String(),
				"messaging.destination.subscription.count": fmt.Sprintf("%d", len(subs)),
			},
			"",
		)
	}

	env := IntegrationEventEnvelope{
		Event:          evt,
		TopicName:      topicName,
		TraceParent:    outTP,
		PublishedAtUTC: time.Now().UTC(),
	}

	if application.RequiresConfirmedDelivery(ctx) {
		env.receipt = make(chan error, len(subs))
	}
	for _, sub := range subs {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case sub.Ch <- env:
		}
	}
	if env.receipt != nil {
		for range subs {
			select {
			case <-ctx.Done():
				return ctx.Err()
			case err := <-env.receipt:
				if err != nil {
					return err
				}
			}
		}
	}
	return nil
}

// GetSnapshot returns the sorted diagnostics snapshot for /api/system/architecture.
func (b *ChannelEventBus) GetSnapshot() Snapshot {
	channels := b.registry.Freeze(b.opts.ChannelCapacity)
	subs := make([]TopicSubscriptionTelemetry, 0, len(channels))
	var totalDelivered, totalRetried, totalDeadLettered int64

	for _, c := range channels {
		del := c.deliveredCount.Load()
		ret := c.retriedCount.Load()
		dl := c.deadLetteredCount.Load()
		totalDelivered += del
		totalRetried += ret
		totalDeadLettered += dl

		subs = append(subs, TopicSubscriptionTelemetry{
			TopicName:         c.TopicName,
			EventTypeName:     c.EventTypeName,
			SubscriptionName:  c.SubscriptionName,
			HandlerTypeName:   c.HandlerTypeName,
			PendingMessages:   len(c.Ch),
			DeliveredCount:    del,
			RetriedCount:      ret,
			DeadLetteredCount: dl,
		})
	}

	sort.Slice(subs, func(i, j int) bool {
		if subs[i].TopicName != subs[j].TopicName {
			return subs[i].TopicName < subs[j].TopicName
		}
		return subs[i].SubscriptionName < subs[j].SubscriptionName
	})

	b.dlMu.RLock()
	dls := make([]DeadLetterItem, 0, len(b.deadLetters))
	for _, s := range b.deadLetters {
		dls = append(dls, s.item)
	}
	b.dlMu.RUnlock()

	sort.Slice(dls, func(i, j int) bool {
		return dls[i].failedTime.After(dls[j].failedTime)
	})

	return Snapshot{
		TotalPublished:    b.totalPublished.Load(),
		TotalDelivered:    totalDelivered,
		TotalRetried:      totalRetried,
		TotalDeadLettered: totalDeadLettered,
		ActiveInFlight:    b.activeInFlight.Load(),
		Subscriptions:     subs,
		DeadLetters:       dls,
	}
}

// ReplayDeadLetter removes a dead-lettered envelope and re-queues it to its target subscriber channel.
func (b *ChannelEventBus) ReplayDeadLetter(ctx context.Context, id uuid.UUID) (bool, error) {
	b.dlMu.RLock()
	stored, ok := b.deadLetters[id]
	b.dlMu.RUnlock()

	if !ok {
		return false, nil
	}

	replay := stored.envelope
	replay.receipt = nil
	select {
	case <-ctx.Done():
		return false, ctx.Err()
	case stored.target.Ch <- replay:
		return true, nil
	}
}

// WaitForIdle waits until all subscriber channels are empty and zero handlers are in-flight.
func (b *ChannelEventBus) WaitForIdle(ctx context.Context, timeout time.Duration) bool {
	channels := b.registry.Freeze(b.opts.ChannelCapacity)
	deadline := time.Now().Add(timeout)

	isIdle := func() bool {
		if b.activeInFlight.Load() > 0 {
			return false
		}
		for _, c := range channels {
			if len(c.Ch) > 0 {
				return false
			}
		}
		return true
	}

	for time.Now().Before(deadline) {
		if isIdle() {
			select {
			case <-ctx.Done():
				return false
			case <-time.After(20 * time.Millisecond):
			}
			if isIdle() {
				return true
			}
		}
		select {
		case <-ctx.Done():
			return false
		case <-time.After(15 * time.Millisecond):
		}
	}
	return false
}
