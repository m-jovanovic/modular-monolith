package domain_test

import (
	"math"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

func TestBaseDomainEventAggregateAndFormatting(t *testing.T) {
	evt := domain.NewBaseDomainEvent("SampleDomainEvent", time.Now())
	if evt.EventID() == uuid.Nil || evt.OccurredOnUTC().IsZero() || evt.EventType() != "SampleDomainEvent" {
		t.Fatalf("unexpected BaseDomainEvent: %+v", evt)
	}

	var agg domain.Aggregate
	agg.Raise(evt)
	evts := agg.DomainEvents()
	if len(evts) != 1 || evts[0].EventID() != evt.EventID() {
		t.Fatalf("unexpected DomainEvents: %+v", evts)
	}
	agg.ClearDomainEvents()
	if len(agg.DomainEvents()) != 0 {
		t.Fatal("expected DomainEvents to be empty after ClearDomainEvents")
	}

	for input, want := range map[string]string{"12.345": "12.34", "12.355": "12.36", "0.125": "0.12", "10": "10.00", "-1.005": "-1.00"} {
		if got := domain.RoundMoney(domain.MustMoney(input)).String(); got != want {
			t.Fatalf("RoundMoney(%s) = %s, want %s (half to even)", input, got, want)
		}
	}

	ts := time.Date(2026, 12, 3, 15, 4, 5, 123456000, time.FixedZone("UTC+2", 7200))
	formatted := domain.FormatUTC(ts)
	if !strings.HasSuffix(formatted, "Z") || !strings.HasPrefix(formatted, "2026-12-03T13:04:05") {
		t.Fatalf("unexpected FormatUTC output: %s", formatted)
	}
}

func TestNormalizePagingNeverOverflowsTheOffset(t *testing.T) {
	page, pageSize, offset := domain.NormalizePaging(math.MaxInt, 100)
	if page != domain.MaxPage || pageSize != 100 || offset != (domain.MaxPage-1)*100 || offset < 0 {
		t.Fatalf("NormalizePaging(MaxInt, 100) = %d, %d, %d", page, pageSize, offset)
	}
	if list := domain.NewPagedList([]int{}, page, pageSize, 10); list.HasNextPage || !list.HasPreviousPage {
		t.Fatalf("a page past the end has no next page: %+v", list)
	}
	if page, pageSize, offset := domain.NormalizePaging(-5, 0); page != 1 || pageSize != 1 || offset != 0 {
		t.Fatalf("NormalizePaging(-5, 0) = %d, %d, %d", page, pageSize, offset)
	}
}
