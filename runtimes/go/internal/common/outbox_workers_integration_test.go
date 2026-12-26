package common_test

import (
	"bytes"
	"context"
	"errors"
	"log/slog"
	"os"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/outbox"
)

type numberedEvt struct {
	N int `json:"n"`
}

type numberedIntegrationEvt struct {
	ID uuid.UUID
	N  int
}

func (e numberedIntegrationEvt) EventID() uuid.UUID     { return e.ID }
func (numberedIntegrationEvt) OccurredOnUTC() time.Time { return time.Time{} }
func (numberedIntegrationEvt) EventTypeName() string    { return "NumberedIntegrationEvent" }

// newOutboxSchema creates a schema that holds only the messaging tables and count numbered messages in
// outbox order. Each test uses its own schema because Go runs the packages' tests side by side.
func newOutboxSchema(t *testing.T, schema string, count int) *pgxpool.Pool {
	t.Helper()
	dbURL := os.Getenv("APP_TEST_DATABASE_URL")
	if dbURL == "" {
		t.Skip("APP_TEST_DATABASE_URL not set")
	}
	ctx := context.Background()
	pool, err := common.NewPgPool(ctx, dbURL)
	if err != nil {
		t.Fatalf("NewPgPool failed: %v", err)
	}
	t.Cleanup(func() {
		_, _ = pool.Exec(context.Background(), "DROP SCHEMA IF EXISTS "+schema+" CASCADE")
		pool.Close()
	})
	createMessagingTables(t, pool, schema)
	_, err = pool.Exec(ctx, `
		INSERT INTO `+schema+`.outbox_messages (id, type, content, occurred_on_utc)
		SELECT gen_random_uuid(), 'Numbered.v1', jsonb_build_object('n', n), now() - make_interval(secs => $1::int - n)
		FROM generate_series(0, $1::int - 1) AS n`, count)
	if err != nil {
		t.Fatalf("filling the outbox of %s failed: %v", schema, err)
	}
	return pool
}

func waitForEmptyOutbox(t *testing.T, pool *pgxpool.Pool, schema string) {
	t.Helper()
	deadline := time.Now().Add(30 * time.Second)
	for {
		var pending int
		if err := pool.QueryRow(context.Background(),
			`SELECT count(*) FROM `+schema+`.outbox_messages WHERE processed_on_utc IS NULL`).Scan(&pending); err != nil {
			t.Fatal(err)
		}
		if pending == 0 {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("%d outbox messages were never processed", pending)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

func TestOutboxWorkersDispatchEveryMessageExactlyOnceAndInParallel(t *testing.T) {
	const schema, total = "modular_monolith_outbox_workers_test", 200
	pool := newOutboxSchema(t, schema, total)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	var mu sync.Mutex
	calls := make(map[int]int)
	var arrived atomic.Int32
	var overlapped atomic.Bool
	second := make(chan struct{})
	tracer := common.NewTelemetry(common.Config{OtelServiceName: "Test"})
	proc := outbox.NewProcessor("WorkersTest", schema, pool, outbox.NewSignal(), map[string][]outbox.Handler{
		"Numbered": {outbox.On("Count", func(_ context.Context, evt numberedEvt) error {
			// The first message stays in its handler until a second one, claimed by another worker,
			// is in its handler too. One worker alone would run into the timeout.
			switch arrived.Add(1) {
			case 1:
				select {
				case <-second:
					overlapped.Store(true)
				case <-time.After(10 * time.Second):
				}
			case 2:
				close(second)
			}
			mu.Lock()
			calls[evt.N]++
			mu.Unlock()
			return nil
		})},
	}, tracer, outbox.Options{MaxAttempts: 3, Workers: 4})
	proc.Start(ctx)
	waitForEmptyOutbox(t, pool, schema)

	if !overlapped.Load() {
		t.Fatal("expected at least two messages to be dispatched at the same time")
	}
	mu.Lock()
	defer mu.Unlock()
	if len(calls) != total {
		t.Fatalf("expected %d distinct messages, got %d", total, len(calls))
	}
	for n, count := range calls {
		if count != 1 {
			t.Fatalf("message %d was dispatched %d times", n, count)
		}
	}
	var consumers, retried int
	if err := pool.QueryRow(ctx, `SELECT
			(SELECT count(*) FROM `+schema+`.outbox_message_consumers),
			(SELECT count(*) FROM `+schema+`.outbox_messages WHERE attempt_count > 0 OR error IS NOT NULL)`).Scan(&consumers, &retried); err != nil {
		t.Fatal(err)
	}
	if consumers != total || retried != 0 {
		t.Fatalf("expected %d recorded handlers and no retries, got %d and %d", total, consumers, retried)
	}
}

func TestOneOutboxWorkerDispatchesUpToDispatchConcurrencyMessagesAtOnce(t *testing.T) {
	const schema, total, concurrency, failing = "modular_monolith_outbox_concurrency_test", 60, 3, 7
	pool := newOutboxSchema(t, schema, total)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	var mu sync.Mutex
	first, second := make(map[int]int), make(map[int]int)
	inFlight, peak := 0, 0
	full := make(chan struct{})
	tracer := common.NewTelemetry(common.Config{OtelServiceName: "Test"})
	proc := outbox.NewProcessor("ConcurrencyTest", schema, pool, outbox.NewSignal(), map[string][]outbox.Handler{
		"Numbered": {
			outbox.On("First", func(_ context.Context, evt numberedEvt) error {
				mu.Lock()
				first[evt.N]++
				inFlight++
				peak = max(peak, inFlight)
				if first[evt.N] == 1 && inFlight == concurrency && len(first) == concurrency {
					close(full)
				}
				mu.Unlock()
				// No message leaves its handler before the only worker has as many in flight as it may.
				select {
				case <-full:
				case <-time.After(10 * time.Second):
				}
				mu.Lock()
				inFlight--
				mu.Unlock()
				return nil
			}),
			outbox.On("Second", func(_ context.Context, evt numberedEvt) error {
				mu.Lock()
				defer mu.Unlock()
				second[evt.N]++
				if evt.N == failing && second[evt.N] == 1 {
					return errors.New("fails once")
				}
				return nil
			}),
		},
	}, tracer, outbox.Options{MaxAttempts: 3, Workers: 1, DispatchConcurrency: concurrency})
	proc.Start(ctx)
	waitForEmptyOutbox(t, pool, schema)

	mu.Lock()
	defer mu.Unlock()
	if peak != concurrency {
		t.Fatalf("expected %d messages in flight at once, got %d", concurrency, peak)
	}
	for n := range total {
		want := 1
		if n == failing {
			want = 2
		}
		// The retry skips the handler that already ran.
		if first[n] != 1 || second[n] != want {
			t.Fatalf("message %d ran its handlers %d and %d times, expected 1 and %d", n, first[n], second[n], want)
		}
	}
	var consumers, retried int
	if err := pool.QueryRow(ctx, `SELECT
			(SELECT count(*) FROM `+schema+`.outbox_message_consumers),
			(SELECT count(*) FROM `+schema+`.outbox_messages WHERE attempt_count > 0)`).Scan(&consumers, &retried); err != nil {
		t.Fatal(err)
	}
	if consumers != 2*total || retried != 1 {
		t.Fatalf("expected %d recorded handlers and only the failing message retried, got %d and %d", 2*total, consumers, retried)
	}
}

func TestSlowMessagesDoNotHoldUpTheOutboxAndFinishOnTheirOwn(t *testing.T) {
	// The slow ones take every slot of the only worker.
	const schema, total, slow, failing = "modular_monolith_outbox_slow_test", 60, 2, 1
	pool := newOutboxSchema(t, schema, total)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	var mu sync.Mutex
	calls := make(map[int]int)
	release := make(chan struct{})
	tracer := common.NewTelemetry(common.Config{OtelServiceName: "Test"})
	proc := outbox.NewProcessor("SlowTest", schema, pool, outbox.NewSignal(), map[string][]outbox.Handler{
		"Numbered": {outbox.On("Slow", func(_ context.Context, evt numberedEvt) error {
			mu.Lock()
			calls[evt.N]++
			call := calls[evt.N]
			mu.Unlock()
			if evt.N < slow && call == 1 {
				<-release
				if evt.N == failing {
					return errors.New("slow and failing")
				}
			}
			return nil
		})},
	}, tracer, outbox.Options{MaxAttempts: 3, RetryDelay: time.Second, Workers: 1, DispatchConcurrency: slow})
	proc.Start(ctx)

	count := func(where string) (n int) {
		t.Helper()
		if err := pool.QueryRow(ctx, `SELECT count(*) FROM `+schema+`.outbox_messages WHERE `+where).Scan(&n); err != nil {
			t.Fatal(err)
		}
		return n
	}
	for deadline := time.Now().Add(20 * time.Second); count(`processed_on_utc IS NOT NULL`) < total-slow; time.Sleep(10 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("the slow messages held up the others")
		}
	}
	// They are not done and have not failed, and no other worker claims them meanwhile.
	if leased := count(`processed_on_utc IS NULL AND attempt_count = 0 AND next_attempt_on_utc > now() + interval '2 seconds'`); leased != slow {
		t.Fatalf("expected %d leased messages, got %d", slow, leased)
	}
	if !proc.HasSlowMessages() {
		t.Fatal("expected the processor to be busy with the slow messages")
	}

	close(release)
	waitForEmptyOutbox(t, pool, schema)
	if retried := count(`attempt_count = 1`); retried != 1 {
		t.Fatalf("expected one failed attempt, got %d", retried)
	}
	mu.Lock()
	defer mu.Unlock()
	for n := range total {
		want := 1
		if n == failing {
			want = 2
		}
		if calls[n] != want {
			t.Fatalf("message %d was handled %d times, expected %d", n, calls[n], want)
		}
	}
}

func TestOnlyAStoppedProcessGivesUpASlowMessage(t *testing.T) {
	const schema = "modular_monolith_outbox_lease_test"
	pool := newOutboxSchema(t, schema, 1)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	tracer := common.NewTelemetry(common.Config{OtelServiceName: "Test"})
	// Every process starts to handle the message once and hangs, unless it ends at once.
	process := func(ctx context.Context, hangs bool) (*outbox.Processor, *atomic.Int32) {
		var calls atomic.Int32
		proc := outbox.NewProcessor("LeaseTest", schema, pool, outbox.NewSignal(), map[string][]outbox.Handler{
			"Numbered": {outbox.On("Slow", func(context.Context, numberedEvt) error {
				calls.Add(1)
				if hangs {
					select {} // Ignores even the end of its context.
				}
				return nil
			})},
		}, tracer, outbox.Options{MaxAttempts: 3, RetryDelay: time.Second, Workers: 1, DispatchConcurrency: 2})
		proc.Start(ctx)
		return proc, &calls
	}
	exec := func(sql string) int64 {
		t.Helper()
		tag, err := pool.Exec(context.Background(), sql)
		if err != nil {
			t.Fatal(err)
		}
		return tag.RowsAffected()
	}
	waitForLease := func() {
		t.Helper()
		for deadline := time.Now().Add(10 * time.Second); exec(`SELECT 1 FROM `+schema+`.outbox_messages
			WHERE next_attempt_on_utc > now() + interval '2 seconds'`) == 0; time.Sleep(10 * time.Millisecond) {
			if time.Now().After(deadline) {
				t.Fatal("the slow message was not leased")
			}
		}
	}

	firstCtx, stopFirst := context.WithCancel(ctx)
	defer stopFirst()
	first, firstCalls := process(firstCtx, true)
	waitForLease()
	_, secondCalls := process(ctx, false)

	// Longer than the first lease, so it must have been renewed.
	time.Sleep(6 * time.Second)
	if firstCalls.Load() != 1 || secondCalls.Load() != 0 {
		t.Fatalf("a leased message was dispatched again: %d and %d calls", firstCalls.Load(), secondCalls.Load())
	}

	stopFirst()
	first.Wait()
	waitForEmptyOutbox(t, pool, schema)
	if firstCalls.Load() != 1 || secondCalls.Load() != 1 {
		t.Fatalf("expected one call in each process, got %d and %d", firstCalls.Load(), secondCalls.Load())
	}
}

func TestAProcessDoesNotDispatchItsOwnSlowMessageAgainWhenTheLeaseEnds(t *testing.T) {
	const schema = "modular_monolith_outbox_lapse_test"
	pool := newOutboxSchema(t, schema, 1)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	var calls atomic.Int32
	release := make(chan struct{})
	tracer := common.NewTelemetry(common.Config{OtelServiceName: "Test"})
	proc := outbox.NewProcessor("LapseTest", schema, pool, outbox.NewSignal(), map[string][]outbox.Handler{
		"Numbered": {outbox.On("Slow", func(context.Context, numberedEvt) error {
			calls.Add(1)
			<-release
			return nil
		})},
	}, tracer, outbox.Options{MaxAttempts: 3, RetryDelay: time.Second, Workers: 1, DispatchConcurrency: 2})
	// Not started, so nothing renews the lease.
	if err := proc.ProcessPending(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := pool.Exec(ctx, `UPDATE `+schema+`.outbox_messages SET next_attempt_on_utc = now() - interval '1 second'`); err != nil {
		t.Fatal(err)
	}
	if err := proc.ProcessPending(ctx); err != nil {
		t.Fatal(err)
	}
	close(release)
	waitForEmptyOutbox(t, pool, schema)
	if calls.Load() != 1 {
		t.Fatalf("the message was dispatched %d times", calls.Load())
	}
}

func TestOneOutboxWorkerAndOneConsumerHandleInOutboxOrder(t *testing.T) {
	// More than two batches, so the order must also hold from one claim to the next.
	const schema, total = "modular_monolith_outbox_order_test", 60
	pool := newOutboxSchema(t, schema, total)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	var mu sync.Mutex
	var handled []int
	subs := eventbus.NewSubscriptions()
	eventbus.Subscribe(subs, "order-test.numbered", "NumberedHandler", func(_ context.Context, evt numberedIntegrationEvt) error {
		if evt.N == 0 {
			time.Sleep(1200 * time.Millisecond) // Longer than a worker's patience: the others still wait.
		}
		mu.Lock()
		handled = append(handled, evt.N)
		mu.Unlock()
		return nil
	})
	dispatcher := eventbus.NewDispatcher(eventbus.Options{ConsumerConcurrency: 1}, nil)
	bus := eventbus.NewInMemoryBus(subs, dispatcher, nil)
	bus.Start(ctx)

	tracer := common.NewTelemetry(common.Config{OtelServiceName: "Test"})
	proc := outbox.NewProcessor("OrderTest", schema, pool, outbox.NewSignal(), map[string][]outbox.Handler{
		"Numbered": {outbox.On("Publish", func(ctx context.Context, evt numberedEvt) error {
			return bus.Publish(ctx, numberedIntegrationEvt{ID: uuid.New(), N: evt.N})
		})},
	}, tracer, outbox.Options{MaxAttempts: 3, Workers: 1})
	proc.Start(ctx)
	waitForEmptyOutbox(t, pool, schema)

	want := make([]int, total)
	for i := range want {
		want[i] = i
	}
	mu.Lock()
	defer mu.Unlock()
	if !slices.Equal(handled, want) {
		t.Fatalf("expected the handling order to be the outbox order, got %v", handled)
	}
}

func TestAShutdownDuringDispatchDoesNotParkTheMessage(t *testing.T) {
	const schema = "modular_monolith_outbox_shutdown_test"
	pool := newOutboxSchema(t, schema, 1)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	var logs bytes.Buffer
	previous := slog.Default()
	slog.SetDefault(slog.New(slog.NewTextHandler(&logs, nil)))
	defer slog.SetDefault(previous)

	proc := outbox.NewProcessor("ShutdownTest", schema, pool, outbox.NewSignal(), map[string][]outbox.Handler{
		"Numbered": {outbox.On("Interrupted", func(ctx context.Context, _ numberedEvt) error {
			cancel()
			return ctx.Err()
		})},
	}, common.NewTelemetry(common.Config{OtelServiceName: "Test"}), outbox.Options{MaxAttempts: 1, Workers: 1})
	if err := proc.ProcessPending(ctx); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected the cancellation, got %v", err)
	}
	if strings.Contains(logs.String(), "stays parked") {
		t.Fatalf("nothing was saved, so nothing is parked: %s", logs.String())
	}
}

func TestEffectiveOutboxWorkersStayWithinHalfOfThePool(t *testing.T) {
	cases := []struct{ configured, poolMax, modules, want int }{
		// The default fits the 64-connection pool, which allows 64 / (2 * 5) = 6.
		{4, 64, 5, 4},
		{8, 64, 5, 6},
		{100, 200, 5, 20},
		// A small pool leaves one worker per module.
		{4, 20, 5, 2},
		{4, 10, 5, 1},
		{4, 0, 5, 1},
		// Below 1 means 1.
		{0, 64, 5, 1},
		{4, 64, 1, 4},
		{4, 64, 0, 4},
	}
	for _, c := range cases {
		if got := outbox.EffectiveWorkers(c.configured, c.poolMax, c.modules); got != c.want {
			t.Errorf("EffectiveWorkers(%d, %d, %d) = %d, want %d", c.configured, c.poolMax, c.modules, got, c.want)
		}
	}
}
