// Package outbox stores domain events in the module's own transaction and dispatches them afterwards.
package outbox

import (
	"context"
	"encoding/json"
	"fmt"
	"log/slog"
	"maps"
	"runtime/debug"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

const (
	batchSize      = 25
	typeVersion    = ".v1"
	maxErrorLength = 1900
	minRetryDelay  = time.Second
)

// A worker waits this long for a message, and then leaves it to finish on its own, so one slow subscriber does not
// hold up the module's other events. While any message is left, something is slow and the wait is short.
const (
	patience      = time.Second
	shortPatience = 25 * time.Millisecond
	// maxLeft bounds the messages that finish on their own, per module. At the limit the workers wait again.
	maxLeft = 1000
	// No other process claims a left message during its lease, which is renewed until the message is finished. If the
	// process dies, the message is dispatched again when the lease ends. A normal stop gives the leases back.
	lease          = 5 * time.Second
	leaseInterval  = time.Second
	releaseTimeout = 2 * time.Second
)

// Options bound how often a failing message is retried, how long processed messages are kept and how
// many workers dispatch one module's outbox.
type Options struct {
	MaxAttempts int
	// RetryDelay is the longest wait between two attempts, see nextAttempt.
	RetryDelay time.Duration
	// RetentionDays deletes processed outbox rows and inbox records older than this; zero or less keeps them.
	RetentionDays int
	// Workers is the number of outbox workers per module; below 1 means 1.
	Workers int
	// DispatchConcurrency is how many messages of its batch one worker has in flight; below 1 means 1. It
	// follows EventBus__ConsumerConcurrency, the number of them one subscription handles at the same time.
	DispatchConcurrency int
}

// OptionsFrom reads Outbox__MaxAttempts, Outbox__RetryDelaySeconds, Outbox__RetentionDays, Outbox__Workers and
// EventBus__ConsumerConcurrency.
func OptionsFrom(cfg common.Config) Options {
	return Options{
		MaxAttempts:         max(1, cfg.OutboxMaxAttempts),
		RetryDelay:          time.Duration(max(0, cfg.OutboxRetryDelaySeconds)) * time.Second,
		RetentionDays:       cfg.OutboxRetentionDays,
		Workers:             cfg.OutboxWorkers,
		DispatchConcurrency: cfg.EventBusConsumerConcurrency,
	}
}

// EffectiveWorkers caps the configured workers per module so that claimed batches never hold more than
// half of the connection pool: a worker keeps its connection for the whole batch while the handlers it
// waits for need connections of their own.
func EffectiveWorkers(configured, poolMax, moduleCount int) int {
	return min(max(1, configured), max(1, poolMax/(2*max(1, moduleCount))))
}

const (
	retentionInterval  = time.Hour
	retentionBatchSize = 1000
)

// Signal is a capacity-1 wakeup channel pulsed right after an outbox transaction commits. Every worker
// of the module waits on it, so one pulse wakes one idle worker; a pulse nobody is waiting for stays
// buffered for the next worker that becomes idle.
type Signal struct {
	ch chan struct{}
}

func NewSignal() *Signal {
	return &Signal{ch: make(chan struct{}, 1)}
}

func (s *Signal) Notify() {
	select {
	case s.ch <- struct{}{}:
	default:
	}
}

// QueueEvents adds the inserts for domain events to a batch the caller sends inside its module transaction,
// so an aggregate and its events travel in one round trip.
func QueueEvents(ctx context.Context, batch *pgx.Batch, schema string, events []domain.DomainEvent) error {
	var traceParent *string
	if tp := common.TraceParentFromContext(ctx); tp != "" {
		traceParent = &tp
	}

	insert := `INSERT INTO ` + common.QualifiedTable(schema, "outbox_messages") + ` (id, type, content, trace_parent, occurred_on_utc)
		VALUES ($1, $2, $3, $4, $5)`
	for _, evt := range events {
		payload, err := json.Marshal(evt)
		if err != nil {
			return fmt.Errorf("marshal domain event %s: %w", evt.EventType(), err)
		}
		batch.Queue(insert, evt.EventID(), evt.EventType()+typeVersion, payload, traceParent, evt.OccurredOnUTC())
	}
	return nil
}

// InsertEvents writes domain events inside the caller's module transaction.
func InsertEvents(ctx context.Context, tx pgx.Tx, schema string, events []domain.DomainEvent) error {
	if len(events) == 0 {
		return nil
	}
	batch := &pgx.Batch{}
	if err := QueueEvents(ctx, batch, schema, events); err != nil {
		return err
	}
	if err := tx.SendBatch(ctx, batch).Close(); err != nil {
		return fmt.Errorf("insert outbox events: %w", err)
	}
	return nil
}

// Handler runs one named handler for a serialized domain event.
type Handler struct {
	Name     string
	Dispatch func(ctx context.Context, rawJSON []byte) error
}

// On wraps a typed domain event handler.
func On[E any](name string, handle func(ctx context.Context, evt E) error) Handler {
	return Handler{
		Name: name,
		Dispatch: func(ctx context.Context, raw []byte) error {
			var evt E
			if err := json.Unmarshal(raw, &evt); err != nil {
				return err
			}
			return handle(ctx, evt)
		},
	}
}

type queries struct {
	claim, consumers, complete, lease, markFailed, listFailed, retry, purgeOutbox, purgeInbox string
}

// purgeSQL deletes one batch of expired processed messages and their consumer rows, returning the count.
func purgeSQL(messages, consumers, foreignKey string) string {
	return `WITH expired AS (
			DELETE FROM ` + messages + `
			WHERE id IN (
				SELECT id FROM ` + messages + `
				WHERE processed_on_utc < now() - make_interval(days => $1)
				ORDER BY processed_on_utc
				LIMIT ` + strconv.Itoa(retentionBatchSize) + `)
			RETURNING id
		), consumers AS (
			DELETE FROM ` + consumers + ` WHERE ` + foreignKey + ` IN (SELECT id FROM expired)
		)
		SELECT COUNT(*)::int FROM expired`
}

func queriesFor(schema string) queries {
	messages := common.QualifiedTable(schema, "outbox_messages")
	consumers := common.QualifiedTable(schema, "outbox_message_consumers")
	return queries{
		purgeOutbox: purgeSQL(messages, consumers, "outbox_message_id"),
		purgeInbox: purgeSQL(
			common.QualifiedTable(schema, "inbox_messages"),
			common.QualifiedTable(schema, "inbox_message_consumers"),
			"inbox_message_id"),
		// Several instances can poll together: SKIP LOCKED hands each one a disjoint batch.
		claim: `SELECT id, type, content, trace_parent, occurred_on_utc, attempt_count
			FROM ` + messages + `
			WHERE processed_on_utc IS NULL
			  AND attempt_count < $2
			  AND (next_attempt_on_utc IS NULL OR next_attempt_on_utc <= now())
			ORDER BY occurred_on_utc
			LIMIT $1
			FOR UPDATE SKIP LOCKED`,
		consumers: `SELECT outbox_message_id, name FROM ` + consumers + ` WHERE outbox_message_id = ANY($1)`,
		// Records the handlers that ran and marks the messages that are done, for a whole batch at once.
		complete: `WITH handled AS (
				INSERT INTO ` + consumers + ` (outbox_message_id, name)
				SELECT * FROM unnest($1::uuid[], $2::text[])
				ON CONFLICT DO NOTHING
			)
			UPDATE ` + messages + `
			SET processed_on_utc = now(), error = NULL, next_attempt_on_utc = NULL
			WHERE id = ANY($3::uuid[])`,
		// Skips a message that a batch or its own outcome is writing at this moment: both set what comes next.
		lease: `UPDATE ` + messages + `
			SET next_attempt_on_utc = clock_timestamp() + $2::interval
			WHERE id IN (
				SELECT id FROM ` + messages + `
				WHERE id = ANY($1::uuid[]) AND processed_on_utc IS NULL
				FOR UPDATE SKIP LOCKED)`,
		markFailed: `UPDATE ` + messages + `
			SET attempt_count = $2, error = $3, next_attempt_on_utc = clock_timestamp() + $4::interval
			WHERE id = $1`,
		listFailed: `SELECT id, type, occurred_on_utc, attempt_count, next_attempt_on_utc, coalesce(error, '')
			FROM ` + messages + `
			WHERE processed_on_utc IS NULL AND attempt_count > 0
			ORDER BY (attempt_count >= $1) DESC, occurred_on_utc DESC, id DESC
			LIMIT $2`,
		// The attempt count stays above zero, so the handlers that already ran are still skipped.
		retry: `UPDATE ` + messages + `
			SET attempt_count = LEAST(1, $2 - 1), next_attempt_on_utc = NULL
			WHERE id = $1 AND processed_on_utc IS NULL AND attempt_count > 0`,
	}
}

// Processor dispatches one module's outbox messages to its domain event handlers. Each message is
// retried until it reaches MaxAttempts (see nextAttempt); after that it stays in the table as a dead letter.
type Processor struct {
	module   string
	pool     *pgxpool.Pool
	sql      queries
	signal   *Signal
	handlers map[string][]Handler
	tracer   *common.Telemetry
	opts     Options
	workers  int
	running  sync.WaitGroup

	leftMu sync.Mutex
	left   map[uuid.UUID]struct{} // the messages that finish on their own

	nextPurge time.Time
}

func NewProcessor(module, schema string, pool *pgxpool.Pool, signal *Signal, handlers map[string][]Handler, tracer *common.Telemetry, opts Options) *Processor {
	return &Processor{
		module:   module,
		pool:     pool,
		sql:      queriesFor(schema),
		signal:   signal,
		handlers: handlers,
		tracer:   tracer,
		opts:     opts,
		workers:  max(1, opts.Workers),
		left:     make(map[uuid.UUID]struct{}),
	}
}

// Start runs the module's outbox workers. The first one drains pending messages on boot, then on every
// commit signal and every two seconds, and purges expired messages. The others have no timer: they wait
// for the signal only, so an idle module still polls the database once every two seconds.
func (p *Processor) Start(ctx context.Context) {
	p.running.Go(func() { p.renewLeases(ctx) })
	p.running.Go(func() {
		ticker := time.NewTicker(2 * time.Second)
		defer ticker.Stop()
		for {
			p.drain(ctx)
			if now := time.Now(); now.After(p.nextPurge) {
				p.nextPurge = now.Add(retentionInterval)
				if purged, err := p.PurgeExpired(ctx); err != nil && ctx.Err() == nil {
					slog.WarnContext(ctx, "purging expired messages failed", "module", p.module, "error", err)
				} else if purged > 0 {
					slog.InfoContext(ctx, "purged expired outbox and inbox messages", "module", p.module, "count", purged)
				}
			}
			select {
			case <-ctx.Done():
				return
			case <-p.signal.ch:
			case <-ticker.C:
			}
		}
	})
	for range p.workers - 1 {
		p.running.Go(func() {
			for {
				select {
				case <-ctx.Done():
					return
				case <-p.signal.ch:
				}
				p.drain(ctx)
			}
		})
	}
}

// Wait blocks until every worker started by Start has returned after its context was cancelled. Then it gives back
// the leases, so another process can dispatch the messages that were still being handled at once.
func (p *Processor) Wait() {
	p.running.Wait()
	if left := p.leftIDs(); len(left) > 0 {
		ctx, cancel := context.WithTimeout(context.Background(), releaseTimeout)
		defer cancel()
		if _, err := p.pool.Exec(ctx, p.sql.lease, left, time.Duration(0)); err != nil {
			slog.Warn("giving back the leases of slow outbox messages failed", "module", p.module, "error", err)
		}
	}
}

func (p *Processor) drain(ctx context.Context) {
	if err := p.ProcessPending(ctx); err != nil && ctx.Err() == nil {
		slog.ErrorContext(ctx, "outbox processing failed", "module", p.module, "error", err)
	}
}

// PurgeExpired deletes processed outbox messages and inbox records older than RetentionDays, in batches.
func (p *Processor) PurgeExpired(ctx context.Context) (int, error) {
	if p.opts.RetentionDays <= 0 {
		return 0, nil
	}
	purged := 0
	for _, sql := range []string{p.sql.purgeOutbox, p.sql.purgeInbox} {
		for {
			var deleted int
			if err := p.pool.QueryRow(ctx, sql, p.opts.RetentionDays).Scan(&deleted); err != nil {
				return purged, err
			}
			purged += deleted
			if deleted < retentionBatchSize {
				break
			}
		}
	}
	return purged, nil
}

// ProcessPending dispatches batches until no message is due.
func (p *Processor) ProcessPending(ctx context.Context) error {
	for {
		more, err := p.processBatch(ctx)
		if err != nil || !more {
			return err
		}
	}
}

type message struct {
	id          uuid.UUID
	eventType   string
	content     []byte
	traceParent *string
	occurredOn  time.Time
	attempts    int
}

// processBatch claims and dispatches one batch. It reports whether another batch may be due.
func (p *Processor) processBatch(ctx context.Context) (bool, error) {
	tx, err := p.pool.Begin(ctx)
	if err != nil {
		return false, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	rows, err := tx.Query(ctx, p.sql.claim, batchSize, p.opts.MaxAttempts)
	if err != nil {
		return false, err
	}
	batch, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (message, error) {
		var m message
		err := row.Scan(&m.id, &m.eventType, &m.content, &m.traceParent, &m.occurredOn, &m.attempts)
		return m, err
	})
	if err != nil {
		return false, err
	}
	// A full batch probably left messages behind: wake one more worker before dispatching this batch,
	// so the number of busy workers grows with the backlog.
	if len(batch) == batchSize && p.workers > 1 {
		p.signal.Notify()
	}

	done, err := p.handledBefore(ctx, tx, batch)
	if err != nil {
		return false, err
	}
	outcomes := p.dispatchAll(ctx, batch, done)
	// Shutting down: nothing can be saved, so the handlers it interrupted are not failures.
	if err := ctx.Err(); err != nil {
		return false, err
	}
	failed, err := p.complete(ctx, tx, batch, outcomes)
	if err != nil {
		return false, err
	}

	if err := tx.Commit(ctx); err != nil {
		return false, err
	}
	// A full batch may have left messages behind, and a failed message with no retry delay is due again at
	// once. Otherwise the outbox is drained and one more claim would only be an empty transaction.
	return len(batch) == batchSize || (failed > 0 && p.opts.RetryDelay <= 0), nil
}

// handledBefore returns the handlers an earlier attempt already ran, per message. Only a retried message
// can have any (each is recorded once it succeeds).
func (p *Processor) handledBefore(ctx context.Context, tx pgx.Tx, batch []message) (map[uuid.UUID][]string, error) {
	var retried []uuid.UUID
	for _, msg := range batch {
		if msg.attempts > 0 {
			retried = append(retried, msg.id)
		}
	}
	if len(retried) == 0 {
		return nil, nil
	}

	rows, err := tx.Query(ctx, p.sql.consumers, retried)
	if err != nil {
		return nil, err
	}
	done := make(map[uuid.UUID][]string, len(retried))
	var id uuid.UUID
	var name string
	_, err = pgx.ForEachRow(rows, []any{&id, &name}, func() error {
		done[id] = append(done[id], name)
		return nil
	})
	return done, err
}

// outcome is what one dispatched message writes back: the handlers that ran, and the error of the one that failed.
type outcome struct {
	handlers []string
	err      error
	left     bool // still being handled: the message writes its own outcome later
}

// dispatchAll starts the messages in claim order with at most DispatchConcurrency of them in flight, so
// 1 finishes each message before it starts the next.
func (p *Processor) dispatchAll(ctx context.Context, batch []message, done map[uuid.UUID][]string) []outcome {
	outcomes := make([]outcome, len(batch))
	slots := make(chan struct{}, max(1, p.opts.DispatchConcurrency))
	var inFlight sync.WaitGroup
	for i, msg := range batch {
		slots <- struct{}{}
		inFlight.Go(func() {
			defer func() { <-slots }()
			outcomes[i] = p.dispatchOrLeave(ctx, msg, done[msg.id])
		})
	}
	inFlight.Wait()
	return outcomes
}

// dispatchOrLeave dispatches one message and waits for it, but not longer than its patience. A message that takes
// longer keeps running and writes its own outcome. With a DispatchConcurrency of 1 the messages are handled
// in order, so the next one always waits.
func (p *Processor) dispatchOrLeave(ctx context.Context, msg message, done []string) outcome {
	if p.isLeft(msg.id) {
		// Its lease ended because it could not be renewed, but this process still handles it.
		return outcome{left: true}
	}
	if p.opts.DispatchConcurrency <= 1 {
		return p.dispatch(ctx, msg, done)
	}
	result := make(chan outcome, 1)
	go func() { result <- p.dispatch(ctx, msg, done) }()

	wait := patience
	if p.HasSlowMessages() {
		wait = shortPatience
	}
	timer := time.NewTimer(wait)
	defer timer.Stop()
	select {
	case finished := <-result:
		return finished
	case <-timer.C:
	}
	if !p.leave(ctx, msg) {
		return <-result
	}
	p.running.Go(func() { p.finishLeft(ctx, msg, result) })
	return outcome{left: true}
}

// leave reports whether there is room for one more message that finishes on its own.
func (p *Processor) leave(ctx context.Context, msg message) bool {
	p.leftMu.Lock()
	defer p.leftMu.Unlock()
	if len(p.left) >= maxLeft {
		return false
	}
	if len(p.left) == 0 {
		slog.WarnContext(ctx, "outbox message is slow; the outbox continues without waiting for it",
			"module", p.module, "messageId", msg.id, "type", msg.eventType)
	}
	p.left[msg.id] = struct{}{}
	return true
}

func (p *Processor) isLeft(id uuid.UUID) bool {
	p.leftMu.Lock()
	defer p.leftMu.Unlock()
	_, ok := p.left[id]
	return ok
}

// HasSlowMessages reports whether any handler is still working beyond its batch.
func (p *Processor) HasSlowMessages() bool {
	p.leftMu.Lock()
	defer p.leftMu.Unlock()
	return len(p.left) > 0
}

func (p *Processor) leftIDs() []uuid.UUID {
	p.leftMu.Lock()
	defer p.leftMu.Unlock()
	return slices.Collect(maps.Keys(p.left))
}

// finishLeft waits for a message that no batch waits for and writes its outcome. If the write fails, the message is
// dispatched again when its lease ends. When ctx ends first, the message stays in left and Wait gives its lease back.
func (p *Processor) finishLeft(ctx context.Context, msg message, result <-chan outcome) {
	var finished outcome
	select {
	case <-ctx.Done():
		return
	case finished = <-result:
	}
	if ctx.Err() != nil {
		return
	}
	// The batch that claimed the message may still hold its row. The update waits for that commit.
	err := pgx.BeginFunc(ctx, p.pool, func(tx pgx.Tx) error {
		_, err := p.complete(ctx, tx, []message{msg}, []outcome{finished})
		return err
	})
	if ctx.Err() != nil {
		return
	}
	if err != nil {
		slog.ErrorContext(ctx, "writing the outcome of a slow outbox message failed",
			"module", p.module, "messageId", msg.id, "error", err)
	}
	p.leftMu.Lock()
	defer p.leftMu.Unlock()
	delete(p.left, msg.id)
}

// renewLeases keeps other processes from claiming the messages that finish on their own, with one statement for all
// of them.
func (p *Processor) renewLeases(ctx context.Context) {
	ticker := time.NewTicker(leaseInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		left := p.leftIDs()
		if len(left) == 0 {
			continue
		}
		if _, err := p.pool.Exec(ctx, p.sql.lease, left, lease); err != nil && ctx.Err() == nil {
			slog.WarnContext(ctx, "renewing the leases of slow outbox messages failed", "module", p.module, "error", err)
		}
	}
}

// complete writes back what the batch did. It commits or rolls back as one transaction, so everything that
// succeeded is written once at the end instead of after every message. It returns how many messages failed.
func (p *Processor) complete(ctx context.Context, tx pgx.Tx, batch []message, outcomes []outcome) (int, error) {
	var processed, handledIDs, left []uuid.UUID
	var handlerNames []string
	writes := &pgx.Batch{}
	failed := 0
	for i, msg := range batch {
		if outcomes[i].left {
			left = append(left, msg.id)
			continue
		}
		for _, name := range outcomes[i].handlers {
			handledIDs = append(handledIDs, msg.id)
			handlerNames = append(handlerNames, name)
		}
		if err := outcomes[i].err; err != nil {
			failed++
			p.tracer.Metrics().Add(common.MetricOutboxFailed, 1, map[string]string{"context": p.module})
			attempts, retryIn := nextAttempt(msg.attempts, time.Since(msg.occurredOn), p.opts.RetryDelay)
			if attempts >= p.opts.MaxAttempts {
				p.tracer.Metrics().Add(common.MetricOutboxParked, 1, map[string]string{"context": p.module})
			}
			p.logFailure(ctx, msg, attempts, retryIn, err)
			writes.Queue(p.sql.markFailed, msg.id, attempts, truncate(err.Error()), retryIn)
			continue
		}
		processed = append(processed, msg.id)
	}
	if len(processed) > 0 {
		p.tracer.Metrics().Add(common.MetricOutboxDispatched, int64(len(processed)), map[string]string{"context": p.module})
	}
	if len(processed) > 0 || len(handledIDs) > 0 {
		writes.Queue(p.sql.complete, handledIDs, handlerNames, processed)
	}
	if len(left) > 0 {
		writes.Queue(p.sql.lease, left, lease)
	}
	if writes.Len() == 0 {
		return 0, nil
	}
	return failed, tx.SendBatch(ctx, writes).Close()
}

// dispatch runs every handler that has not yet succeeded for msg.
func (p *Processor) dispatch(ctx context.Context, msg message, done []string) outcome {
	eventType, ok := strings.CutSuffix(msg.eventType, typeVersion)
	handlers := p.handlers[eventType]
	if !ok || len(handlers) == 0 {
		return outcome{err: fmt.Errorf("unsupported outbox event type %q", msg.eventType)}
	}

	traceParent := ""
	if msg.traceParent != nil {
		traceParent = *msg.traceParent
	}
	msgCtx := common.WithTraceParent(ctx, traceParent)

	var result outcome
	for _, h := range handlers {
		if slices.Contains(done, h.Name) {
			continue
		}
		start := time.Now().UTC()
		handlerErr := dispatchRecovering(msgCtx, h, msg.content)
		errText := ""
		if handlerErr != nil {
			errText = handlerErr.Error()
		}
		p.tracer.RecordSpan("dispatch "+p.module+"."+h.Name, common.SpanKindInternal, traceParent, start, time.Now().UTC(), map[string]string{
			"modular_monolith.module":       p.module,
			"modular_monolith.outbox.id":    msg.id.String(),
			"modular_monolith.outbox.event": msg.eventType,
		}, errText)
		if handlerErr != nil {
			result.err = handlerErr
			return result
		}
		result.handlers = append(result.handlers, h.Name)
	}
	return result
}

// dispatchRecovering runs one handler and turns a panic into an error, so the message is retried and
// parked like any other failure instead of ending the process.
func dispatchRecovering(ctx context.Context, h Handler, raw []byte) (err error) {
	defer func() {
		if recovered := recover(); recovered != nil {
			slog.ErrorContext(ctx, "outbox handler panicked", "handler", h.Name, "panic", recovered, "stack", string(debug.Stack()))
			err = fmt.Errorf("handler %s panicked: %v", h.Name, recovered)
		}
	}()
	return h.Dispatch(ctx, raw)
}

// nextAttempt returns the attempt count of a message that failed again and how long it waits for the next attempt.
// A young message waits a quarter of its age, so it is handled soon after a short outage. The quick
// retries count only once per retryDelay of its age, so it is parked as late as if every wait were a full retryDelay.
func nextAttempt(attempts int, age, retryDelay time.Duration) (int, time.Duration) {
	if delay := max(minRetryDelay, age/4); delay < retryDelay {
		return max(1, attempts, 1+int(age/retryDelay)), delay
	}
	return attempts + 1, retryDelay
}

func (p *Processor) logFailure(ctx context.Context, msg message, attempts int, retryIn time.Duration, err error) {
	if attempts >= p.opts.MaxAttempts {
		slog.ErrorContext(ctx, "outbox message exhausted its attempts and stays parked",
			"module", p.module, "messageId", msg.id, "type", msg.eventType, "attempts", attempts, "error", err)
		return
	}
	slog.WarnContext(ctx, "outbox message failed; retrying later",
		"module", p.module, "messageId", msg.id, "type", msg.eventType, "attempt", attempts, "retryIn", retryIn, "error", err)
}

// truncate cuts s to at most maxErrorLength bytes without splitting a UTF-8 sequence, and replaces any
// invalid byte, because PostgreSQL rejects text that is not valid UTF-8.
func truncate(s string) string {
	s = strings.ReplaceAll(strings.ToValidUTF8(s, "?"), "\x00", "?")
	if len(s) <= maxErrorLength {
		return s
	}
	cut := maxErrorLength
	for cut > 0 && !utf8.RuneStart(s[cut]) {
		cut--
	}
	return s[:cut]
}
