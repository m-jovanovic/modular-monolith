package outbox

import (
	"cmp"
	"context"
	"slices"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
)

const maxFailedListed = 100

// FailedMessage is an unprocessed outbox message whose last dispatch failed.
type FailedMessage struct {
	ID            uuid.UUID `json:"id"`
	Module        string    `json:"module"`
	Type          string    `json:"type"`
	OccurredOnUTC time.Time `json:"occurredOnUtc"`
	Attempts      int       `json:"attempts"`
	// IsParked means every attempt is used up: the message stays until someone retries it.
	IsParked         bool       `json:"isParked"`
	NextAttemptOnUTC *time.Time `json:"nextAttemptOnUtc"`
	Error            string     `json:"error"`
}

// ListFailed returns the failed messages of every module, parked ones first, then newest first.
func ListFailed(ctx context.Context, processors []*Processor) ([]FailedMessage, error) {
	all := make([]FailedMessage, 0)
	for _, p := range processors {
		rows, err := p.pool.Query(ctx, p.sql.listFailed, p.opts.MaxAttempts, maxFailedListed)
		if err != nil {
			return nil, err
		}
		messages, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (FailedMessage, error) {
			m := FailedMessage{Module: p.module}
			err := row.Scan(&m.ID, &m.Type, &m.OccurredOnUTC, &m.Attempts, &m.NextAttemptOnUTC, &m.Error)
			m.OccurredOnUTC = m.OccurredOnUTC.UTC()
			m.IsParked = m.Attempts >= p.opts.MaxAttempts
			if m.IsParked {
				m.NextAttemptOnUTC = nil
			} else if m.NextAttemptOnUTC != nil {
				next := m.NextAttemptOnUTC.UTC()
				m.NextAttemptOnUTC = &next
			}
			return m, err
		})
		if err != nil {
			return nil, err
		}
		all = append(all, messages...)
	}
	slices.SortFunc(all, func(a, b FailedMessage) int {
		if a.IsParked != b.IsParked {
			if a.IsParked {
				return -1
			}
			return 1
		}
		return cmp.Or(b.OccurredOnUTC.Compare(a.OccurredOnUTC), strings.Compare(b.ID.String(), a.ID.String()))
	})
	return all[:min(len(all), maxFailedListed)], nil
}

// Retry makes a failed message of the named module due now and wakes its outbox. It returns false when the
// module is unknown or the message is not a failed, unprocessed one.
func Retry(ctx context.Context, processors []*Processor, module string, id uuid.UUID) (bool, error) {
	for _, p := range processors {
		if !strings.EqualFold(p.module, module) {
			continue
		}
		tag, err := p.pool.Exec(ctx, p.sql.retry, id, p.opts.MaxAttempts)
		if err != nil || tag.RowsAffected() == 0 {
			return false, err
		}
		p.signal.Notify()
		return true, nil
	}
	return false, nil
}
