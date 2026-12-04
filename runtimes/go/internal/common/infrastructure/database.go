package infrastructure

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

// SystemClock provides production UTC timestamps.
type SystemClock struct{}

func NewSystemClock() SystemClock     { return SystemClock{} }
func (SystemClock) NowUTC() time.Time { return time.Now().UTC() }

type cacheEntry struct {
	val       any
	expiresAt time.Time
}

// InMemoryCache provides thread-safe TTL caching (used for 5-minute RBAC permission caching).
type InMemoryCache struct {
	mu    sync.RWMutex
	items map[string]cacheEntry
}

func NewInMemoryCache() *InMemoryCache {
	return &InMemoryCache{items: make(map[string]cacheEntry)}
}

func (c *InMemoryCache) Get(key string) (any, bool) {
	c.mu.RLock()
	entry, ok := c.items[key]
	c.mu.RUnlock()
	if !ok {
		return nil, false
	}
	if time.Now().UTC().After(entry.expiresAt) {
		c.Remove(key)
		return nil, false
	}
	return entry.val, true
}

func (c *InMemoryCache) Set(key string, val any, ttl time.Duration) {
	c.mu.Lock()
	c.items[key] = cacheEntry{
		val:       val,
		expiresAt: time.Now().UTC().Add(ttl),
	}
	c.mu.Unlock()
}

func (c *InMemoryCache) Remove(key string) {
	c.mu.Lock()
	delete(c.items, key)
	c.mu.Unlock()
}

// NewPgPool initializes a PostgreSQL connection pool via pgxpool.
func NewPgPool(ctx context.Context, databaseURL string) (*pgxpool.Pool, error) {
	poolCfg, err := pgxpool.ParseConfig(databaseURL)
	if err != nil {
		return nil, fmt.Errorf("parse database config: %w", err)
	}
	poolCfg.MaxConns = 30
	poolCfg.MinConns = 2
	pool, err := pgxpool.NewWithConfig(ctx, poolCfg)
	if err != nil {
		return nil, fmt.Errorf("create pgx pool: %w", err)
	}
	if err := pool.Ping(ctx); err != nil {
		pool.Close()
		return nil, fmt.Errorf("ping postgres: %w", err)
	}
	return pool, nil
}

// VerifyZeroPublicSchemaTables fails startup if any BASE TABLE exists in PostgreSQL's public schema.
func VerifyZeroPublicSchemaTables(ctx context.Context, pool *pgxpool.Pool) error {
	const sql = `
		SELECT table_name
		FROM information_schema.tables
		WHERE table_schema = 'public'
		  AND table_type = 'BASE TABLE'
		ORDER BY table_name`

	rows, err := pool.Query(ctx, sql)
	if err != nil {
		return fmt.Errorf("query public schema tables: %w", err)
	}
	defer rows.Close()

	var leaked []string
	for rows.Next() {
		var name string
		if err := rows.Scan(&name); err != nil {
			return err
		}
		leaked = append(leaked, name)
	}
	if err := rows.Err(); err != nil {
		return err
	}
	if len(leaked) > 0 {
		return fmt.Errorf("schema isolation violation: tables found in 'public' schema: %s", strings.Join(leaked, ", "))
	}
	return nil
}

// CheckSchemaReady verifies connectivity and existence of a module schema for /ready health reporting.
func CheckSchemaReady(ctx context.Context, pool *pgxpool.Pool, schemaName string) error {
	const sql = `
		SELECT EXISTS (
			SELECT 1
			FROM information_schema.schemata
			WHERE schema_name = $1
		)`
	var exists bool
	if err := pool.QueryRow(ctx, sql, schemaName).Scan(&exists); err != nil {
		return err
	}
	if !exists {
		return fmt.Errorf("schema '%s' does not exist", schemaName)
	}
	return nil
}

// OutboxSignal provides a bounded capacity-1 wakeup channel pulsed immediately after an outbox transaction commits.
type OutboxSignal struct {
	ch chan struct{}
}

func NewOutboxSignal() *OutboxSignal {
	return &OutboxSignal{ch: make(chan struct{}, 1)}
}

func (s *OutboxSignal) Notify() {
	select {
	case s.ch <- struct{}{}:
	default:
	}
}

func (s *OutboxSignal) Chan() <-chan struct{} {
	return s.ch
}

// OutboxSQL holds explicit schema-qualified SQL statements supplied by each module's infrastructure package.
type OutboxSQL struct {
	InsertMessageSQL    string
	FetchPendingSQL     string
	FetchConsumersSQL   string
	InsertConsumerSQL   string
	MarkProcessedSQL    string
	CountUnprocessedSQL string
}

// InsertOutboxEvents writes domain events atomically inside the caller's module DB transaction.
func InsertOutboxEvents(ctx context.Context, tx pgx.Tx, insertSQL string, events []domain.DomainEvent) error {
	if len(events) == 0 {
		return nil
	}
	var traceParent *string
	if tp := application.TraceParentFromContext(ctx); tp != "" {
		traceParent = &tp
	}

	for _, evt := range events {
		payload, err := json.Marshal(evt)
		if err != nil {
			return fmt.Errorf("marshal domain event %s: %w", evt.EventType(), err)
		}
		if _, err := tx.Exec(
			ctx,
			insertSQL,
			evt.EventID(),
			evt.EventType()+".v1",
			payload,
			traceParent,
			evt.OccurredOnUTC(),
		); err != nil {
			return fmt.Errorf("insert outbox event %s: %w", evt.EventType(), err)
		}
	}
	return nil
}

// DomainEventDispatcher executes a named handler for a serialized outbox domain event.
type DomainEventDispatcher struct {
	HandlerName string
	Dispatch    func(ctx context.Context, rawJSON []byte) error
}

// OutboxProcessor polls and wakes via OutboxSignal to dispatch a module's outbox messages to DomainEventHandlers.
type OutboxProcessor struct {
	moduleName string
	pool       *pgxpool.Pool
	queries    OutboxSQL
	signal     *OutboxSignal
	handlers   map[string][]DomainEventDispatcher
	tracer     application.SpanRecorder
	busyCount  atomic.Int64
}

func NewOutboxProcessor(
	moduleName string,
	pool *pgxpool.Pool,
	queries OutboxSQL,
	signal *OutboxSignal,
	handlers map[string][]DomainEventDispatcher,
	tracer application.SpanRecorder,
) *OutboxProcessor {
	return &OutboxProcessor{
		moduleName: moduleName,
		pool:       pool,
		queries:    queries,
		signal:     signal,
		handlers:   handlers,
		tracer:     tracer,
	}
}

func (p *OutboxProcessor) IsBusy() bool {
	return p.busyCount.Load() > 0
}

func (p *OutboxProcessor) Start(ctx context.Context) {
	go func() {
		ticker := time.NewTicker(2 * time.Second)
		defer ticker.Stop()

		// Process any pre-existing pending messages on boot.
		_ = p.ProcessPending(ctx)

		for {
			select {
			case <-ctx.Done():
				return
			case <-p.signal.Chan():
				_ = p.ProcessPending(ctx)
			case <-ticker.C:
				_ = p.ProcessPending(ctx)
			}
		}
	}()
}

type outboxRow struct {
	id          uuid.UUID
	eventType   string
	content     []byte
	traceParent *string
	occurredAt  time.Time
}

func (p *OutboxProcessor) ProcessPending(ctx context.Context) error {
	p.busyCount.Add(1)
	defer p.busyCount.Add(-1)

	deferred := []uuid.UUID{}
	for {
		processedAny, err := p.processBatch(ctx, &deferred)
		if err != nil {
			return err
		}
		if !processedAny {
			return nil
		}
	}
}

func (p *OutboxProcessor) processBatch(ctx context.Context, deferred *[]uuid.UUID) (bool, error) {
	tx, err := p.pool.Begin(ctx)
	if err != nil {
		return false, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	rows, err := tx.Query(ctx, p.queries.FetchPendingSQL, 25, *deferred)
	if err != nil {
		return false, err
	}

	var batch []outboxRow
	for rows.Next() {
		var r outboxRow
		if err := rows.Scan(&r.id, &r.eventType, &r.content, &r.traceParent, &r.occurredAt); err != nil {
			rows.Close()
			return false, err
		}
		batch = append(batch, r)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return false, err
	}

	if len(batch) == 0 {
		return false, nil
	}

	for _, msg := range batch {
		alreadyRan := make(map[string]struct{})
		cRows, err := tx.Query(ctx, p.queries.FetchConsumersSQL, msg.id)
		if err != nil {
			return false, err
		}
		for cRows.Next() {
			var name string
			if err := cRows.Scan(&name); err != nil {
				cRows.Close()
				return false, err
			}
			alreadyRan[name[strings.LastIndexByte(name, '.')+1:]] = struct{}{}
		}
		cRows.Close()

		tp := ""
		if msg.traceParent != nil {
			tp = *msg.traceParent
		}
		msgCtx := application.WithConfirmedDelivery(application.WithTraceParent(ctx, tp))

		var errText *string
		wireType := strings.TrimSuffix(msg.eventType, ".v1")
		simpleType := wireType[strings.LastIndexByte(wireType, '.')+1:]
		dispatchers := p.handlers[simpleType]
		if len(dispatchers) == 0 {
			reason := "Unsupported outbox event type: " + msg.eventType
			errText = &reason
		}
		payload, payloadErr := decodeOutboxPayload(msg.content, msg.id, msg.occurredAt)
		for _, d := range dispatchers {
			if _, done := alreadyRan[d.HandlerName]; done {
				continue
			}
			startUTC := time.Now().UTC()
			dErr := payloadErr
			if dErr == nil {
				dErr = d.Dispatch(msgCtx, payload)
			}
			endUTC := time.Now().UTC()

			errStr := ""
			if dErr != nil {
				errStr = dErr.Error()
			}
			if p.tracer != nil {
				p.tracer.RecordSpan(
					fmt.Sprintf("outbox.dispatch %s.%s", p.moduleName, d.HandlerName),
					application.SpanKindInternal,
					tp,
					startUTC,
					endUTC,
					map[string]string{
						"orbit.module":       p.moduleName,
						"orbit.outbox.id":    msg.id.String(),
						"orbit.outbox.event": msg.eventType,
					},
					errStr,
				)
			}

			if dErr != nil {
				truncated := dErr.Error()
				if len(truncated) > 1900 {
					truncated = truncated[:1900]
				}
				errText = &truncated
				break
			}

			if _, err := tx.Exec(ctx, p.queries.InsertConsumerSQL, msg.id, d.HandlerName); err != nil {
				return false, err
			}
		}

		var processedAt *time.Time
		if errText == nil {
			now := time.Now().UTC()
			processedAt = &now
		} else {
			*deferred = append(*deferred, msg.id)
		}
		if _, err := tx.Exec(ctx, p.queries.MarkProcessedSQL, processedAt, errText, msg.id); err != nil {
			return false, err
		}
	}

	if err := tx.Commit(ctx); err != nil {
		return false, err
	}
	return true, nil
}

// Legacy writers may omit event metadata or encode monetary fields as decimal strings.
func decodeOutboxPayload(content []byte, id uuid.UUID, occurred time.Time) ([]byte, error) {
	var fields map[string]any
	decoder := json.NewDecoder(bytes.NewReader(content))
	decoder.UseNumber()
	if err := decoder.Decode(&fields); err != nil {
		return nil, err
	}
	if fields == nil {
		return nil, fmt.Errorf("outbox payload must be an object")
	}
	if fields["id"] == nil {
		fields["id"] = id
	}
	if fields["occurredOnUtc"] == nil {
		fields["occurredOnUtc"] = occurred.UTC()
	}
	normalizeOutboxPrices(fields)
	return json.Marshal(fields)
}

func normalizeOutboxPrices(value any) {
	switch fields := value.(type) {
	case []any:
		for _, item := range fields {
			normalizeOutboxPrices(item)
		}
	case map[string]any:
		for key, item := range fields {
			switch key {
			case "unitPrice", "newUnitPrice", "previousUnitPrice":
				if price, ok := item.(string); ok {
					fields[key] = json.Number(price)
				}
			default:
				normalizeOutboxPrices(item)
			}
		}
	}
}

// InboxSQL holds explicit schema-qualified SQL statements for a module's idempotent transactional inbox.
type InboxSQL struct {
	CheckConsumerExistsSQL string
	InsertInboxMessageSQL  string
	InsertInboxConsumerSQL string
}

type ambientTxState struct {
	tx         pgx.Tx
	postCommit []func()
}

type txCtxKey struct{}

// AmbientTx retrieves an active ambient pgx.Tx (created by ExecuteIdempotentInbox or ExecuteWithNewTx) from ctx if present.
func AmbientTx(ctx context.Context) (pgx.Tx, func(fn func()), bool) {
	st, ok := ctx.Value(txCtxKey{}).(*ambientTxState)
	if !ok || st == nil {
		return nil, nil, false
	}
	return st.tx, func(fn func()) {
		st.postCommit = append(st.postCommit, fn)
	}, true
}

// ExecuteWithNewTx begins a new pgx.Tx, attaches it as an ambient transaction on ctx, commits on success, and fires post-commit hooks.
func ExecuteWithNewTx(ctx context.Context, pool *pgxpool.Pool, fn func(txCtx context.Context) error) error {
	tx, err := pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	state := &ambientTxState{tx: tx}
	txCtx := context.WithValue(ctx, txCtxKey{}, state)

	if err := fn(txCtx); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	for _, cb := range state.postCommit {
		cb()
	}
	return nil
}

// RunInTx executes fn inside an ambient transaction if one exists in ctx, or begins and commits a new transaction.
func RunInTx(ctx context.Context, pool *pgxpool.Pool, fn func(ctx context.Context, tx pgx.Tx, afterCommit func(func())) error) error {
	if tx, onCommit, ok := AmbientTx(ctx); ok {
		return fn(ctx, tx, onCommit)
	}

	tx, err := pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	var callbacks []func()
	addCallback := func(cb func()) {
		callbacks = append(callbacks, cb)
	}

	if err := fn(ctx, tx, addCallback); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	for _, cb := range callbacks {
		cb()
	}
	return nil
}

// ExecuteIdempotentInbox runs an integration event handler inside a consumer DB transaction,
// recording inbox_messages + inbox_message_consumers atomically alongside domain/projection writes.
func ExecuteIdempotentInbox(
	ctx context.Context,
	pool *pgxpool.Pool,
	queries InboxSQL,
	consumerName string,
	evt application.IntegrationEvent,
	work func(ctx context.Context, tx pgx.Tx) error,
) error {
	tx, err := pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock(hashtextextended($1::uuid::text || ':' || $2, 1))", evt.EventID(), consumerName); err != nil {
		return err
	}
	var alreadyConsumed bool
	if err := tx.QueryRow(ctx, queries.CheckConsumerExistsSQL, evt.EventID(), consumerName, evt.EventTypeName()+"Handler").Scan(&alreadyConsumed); err != nil {
		return err
	}
	if alreadyConsumed {
		return nil
	}

	payload, err := json.Marshal(evt)
	if err != nil {
		return err
	}

	now := time.Now().UTC()
	if _, err := tx.Exec(
		ctx,
		queries.InsertInboxMessageSQL,
		evt.EventID(),
		evt.EventTypeName(),
		payload,
		evt.OccurredOnUTC(),
		now,
	); err != nil {
		return err
	}

	if _, err := tx.Exec(ctx, queries.InsertInboxConsumerSQL, evt.EventID(), consumerName); err != nil {
		return err
	}

	state := &ambientTxState{tx: tx}
	txCtx := context.WithValue(ctx, txCtxKey{}, state)

	if err := work(txCtx, tx); err != nil {
		return err
	}

	if err := tx.Commit(ctx); err != nil {
		return err
	}
	for _, cb := range state.postCommit {
		cb()
	}
	return nil
}
