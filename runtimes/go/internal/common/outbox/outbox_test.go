package outbox

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"
	"unicode/utf8"
)

func TestTruncateKeepsValidUTF8(t *testing.T) {
	if got := truncate("short"); got != "short" {
		t.Fatalf("short text must be kept, got %q", got)
	}
	// "é" is two bytes, so a cut at maxErrorLength would land inside it.
	long := strings.Repeat("a", maxErrorLength-1) + strings.Repeat("é", 10)
	got := truncate(long)
	if !utf8.ValidString(got) || len(got) > maxErrorLength || len(got) != maxErrorLength-1 {
		t.Fatalf("expected %d valid bytes, got %d (valid=%t)", maxErrorLength-1, len(got), utf8.ValidString(got))
	}
	if got := truncate("bad \xff byte"); !utf8.ValidString(got) {
		t.Fatalf("invalid UTF-8 must be replaced, got %q", got)
	}
}

func TestDispatchRecoveringTurnsAPanicIntoAnError(t *testing.T) {
	panicking := Handler{Name: "Panicking", Dispatch: func(context.Context, []byte) error { panic("handler bug") }}
	if err := dispatchRecovering(context.Background(), panicking, nil); err == nil || !strings.Contains(err.Error(), "Panicking panicked: handler bug") {
		t.Fatalf("expected the panic as an error, got %v", err)
	}
	failing := Handler{Name: "Failing", Dispatch: func(context.Context, []byte) error { return errors.New("boom") }}
	if err := dispatchRecovering(context.Background(), failing, nil); err == nil || err.Error() != "boom" {
		t.Fatalf("an ordinary error must pass through, got %v", err)
	}
}

func TestAFailedMessageIsRetriedSoonWhileItIsYoung(t *testing.T) {
	const delay = 30 * time.Second
	for _, tc := range []struct {
		attempts     int
		age, longest time.Duration
		wantAttempts int
		wantDelay    time.Duration
	}{
		{0, 0, delay, 1, time.Second},
		{0, -time.Minute, delay, 1, time.Second}, // clocks of two instances can differ
		{1, 20 * time.Second, delay, 1, 5 * time.Second},
		{1, 44 * time.Second, delay, 2, 11 * time.Second},
		{3, 116 * time.Second, delay, 4, 29 * time.Second},
		// From here on every attempt counts and waits the full delay.
		{4, 120 * time.Second, delay, 5, delay},
		{9, time.Hour, delay, 10, delay},
		{0, 0, time.Second, 1, time.Second},
		{1, 0, time.Second, 2, time.Second},
		{1, 0, 0, 2, 0},
	} {
		attempts, wait := nextAttempt(tc.attempts, tc.age, tc.longest)
		if attempts != tc.wantAttempts || wait != tc.wantDelay {
			t.Errorf("nextAttempt(%d, %v, %v) = %d, %v; want %d, %v",
				tc.attempts, tc.age, tc.longest, attempts, wait, tc.wantAttempts, tc.wantDelay)
		}
	}
}
