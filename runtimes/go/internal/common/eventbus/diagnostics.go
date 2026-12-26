package eventbus

import (
	"context"
	"sort"
	"sync"
	"time"

	"github.com/google/uuid"
	"golang.org/x/sync/singleflight"
)

// queueDepthTimeout bounds how long a snapshot waits for the broker. The web console reads the snapshot before
// it shows anything, so a broker that hangs must not hold it up.
const queueDepthTimeout = 2 * time.Second

// TopicSubscriptionTelemetry reports one subscription's counters.
type TopicSubscriptionTelemetry struct {
	TopicName         string `json:"topicName"`
	EventTypeName     string `json:"eventTypeName"`
	SubscriptionName  string `json:"subscriptionName"`
	HandlerTypeName   string `json:"handlerTypeName"`
	PendingMessages   int    `json:"pendingMessages"`
	DeliveredCount    int64  `json:"deliveredCount"`
	RetriedCount      int64  `json:"retriedCount"`
	DeadLetteredCount int64  `json:"deadLetteredCount"`
	// DeadLetterQueueMessages is the depth of the broker dead-letter queue; zero in memory.
	DeadLetterQueueMessages int `json:"deadLetterQueueMessages"`
}

// Snapshot is the anonymous-safe view: counters and subscriptions, no error text.
type Snapshot struct {
	Transport         string                       `json:"transport"`
	TotalPublished    int64                        `json:"totalPublished"`
	TotalDelivered    int64                        `json:"totalDelivered"`
	TotalRetried      int64                        `json:"totalRetried"`
	TotalDeadLettered int64                        `json:"totalDeadLettered"`
	ActiveInFlight    int64                        `json:"activeInFlight"`
	Subscriptions     []TopicSubscriptionTelemetry `json:"subscriptions"`
}

// Diagnostics reads the dispatcher and the selected transport for the system endpoints and tests.
type Diagnostics struct {
	bus        Bus
	subs       *Subscriptions
	dispatcher *Dispatcher
	depthReads singleflight.Group
}

type queueDepths struct{ pending, deadLetters int }

func NewDiagnostics(bus Bus, subs *Subscriptions, dispatcher *Dispatcher) *Diagnostics {
	return &Diagnostics{bus: bus, subs: subs, dispatcher: dispatcher}
}

func (d *Diagnostics) Snapshot(ctx context.Context) Snapshot {
	depths := d.queueDepths(ctx)
	snap := Snapshot{
		Transport:      d.bus.TransportName(),
		TotalPublished: d.dispatcher.published.Load(),
		ActiveInFlight: d.dispatcher.inFlight.Load(),
		Subscriptions:  make([]TopicSubscriptionTelemetry, 0),
	}
	for _, sub := range d.subs.All() {
		row := TopicSubscriptionTelemetry{
			TopicName:         sub.TopicName,
			EventTypeName:     sub.EventTypeName,
			SubscriptionName:  sub.Name,
			HandlerTypeName:   sub.HandlerTypeName,
			PendingMessages:   depths[sub.Name].pending,
			DeliveredCount:    sub.delivered.Load(),
			RetriedCount:      sub.retried.Load(),
			DeadLetteredCount: sub.deadLettered.Load(),

			DeadLetterQueueMessages: depths[sub.Name].deadLetters,
		}
		snap.TotalDelivered += row.DeliveredCount
		snap.TotalRetried += row.RetriedCount
		snap.TotalDeadLettered += row.DeadLetteredCount
		snap.Subscriptions = append(snap.Subscriptions, row)
	}
	return snap
}

// queueDepths asks for the depth of every queue at the same time, because each answer is a round trip to the
// broker. Snapshots share a read that is still running, so a broker that hangs collects only one. Without an
// answer in time the depths are zero, as they are while the broker is unreachable.
func (d *Diagnostics) queueDepths(ctx context.Context) map[string]queueDepths {
	read := d.depthReads.DoChan("", func() (any, error) {
		ctx := context.WithoutCancel(ctx)
		subs := d.subs.All()
		found := make([]queueDepths, len(subs))
		var reads sync.WaitGroup
		for i, sub := range subs {
			reads.Go(func() { found[i].pending = d.bus.PendingCount(ctx, sub.Name) })
			reads.Go(func() { found[i].deadLetters = d.bus.DeadLetterCount(ctx, sub.Name) })
		}
		reads.Wait()
		depths := make(map[string]queueDepths, len(subs))
		for i, sub := range subs {
			depths[sub.Name] = found[i]
		}
		return depths, nil
	})
	select {
	case result := <-read:
		return result.Val.(map[string]queueDepths)
	case <-ctx.Done():
	case <-time.After(queueDepthTimeout):
	}
	return nil
}

// DeadLetters lists dead-lettered deliveries, newest first.
func (d *Diagnostics) DeadLetters() []DeadLetterItem {
	items := d.dispatcher.deadLetterList()
	sort.Slice(items, func(i, j int) bool { return items[i].FailedAtUTC.After(items[j].FailedAtUTC) })
	return items
}

// ReplayDeadLetter runs the dead-lettered delivery's handler again in this process. found is false for an
// unknown id; err is the handler's error when it used up its attempts again.
func (d *Diagnostics) ReplayDeadLetter(ctx context.Context, id uuid.UUID) (found bool, err error) {
	return d.dispatcher.replay(ctx, id, d.bus.TransportName())
}

// Redrive moves a subscription's broker dead letters back to its queue. found is false for an unknown name.
func (d *Diagnostics) Redrive(ctx context.Context, subscription string) (moved int, found bool, err error) {
	for _, sub := range d.subs.All() {
		if sub.Name == subscription {
			moved, err = d.bus.Redrive(ctx, subscription)
			return moved, true, err
		}
	}
	return 0, false, nil
}

// WaitForIdle waits until no handler runs and no subscription has pending messages.
func (d *Diagnostics) WaitForIdle(ctx context.Context, timeout time.Duration) bool {
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if d.isIdle(ctx) {
			if !sleep(ctx, 20*time.Millisecond) {
				return false
			}
			if d.isIdle(ctx) {
				return true
			}
		}
		if !sleep(ctx, 15*time.Millisecond) {
			return false
		}
	}
	return false
}

func (d *Diagnostics) isIdle(ctx context.Context) bool {
	if d.dispatcher.inFlight.Load() > 0 {
		return false
	}
	for _, sub := range d.subs.All() {
		if d.bus.PendingCount(ctx, sub.Name) > 0 {
			return false
		}
	}
	return true
}

func sleep(ctx context.Context, d time.Duration) bool {
	select {
	case <-ctx.Done():
		return false
	case <-time.After(d):
		return true
	}
}
