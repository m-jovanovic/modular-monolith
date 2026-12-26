package auth

import (
	"context"
	"errors"
	"testing"
	"time"
)

func TestPasswordHasherWaitsForASlotUntilTheRequestIsCancelled(t *testing.T) {
	h := NewArgon2idPasswordHasher()
	for range cap(h.slots) {
		if err := h.acquire(t.Context()); err != nil {
			t.Fatal(err)
		}
	}

	cancelled, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := h.Hash(cancelled, "Secret!Password1"); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected Hash to give up when its request is cancelled, got %v", err)
	}
	if _, err := h.Verify(cancelled, "Secret!Password1", ""); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected Verify to give up when its request is cancelled, got %v", err)
	}

	hashed := make(chan error, 1)
	go func() {
		_, err := h.Hash(t.Context(), "Secret!Password1")
		hashed <- err
	}()
	select {
	case err := <-hashed:
		t.Fatalf("expected Hash to wait while every slot is taken (err=%v)", err)
	case <-time.After(100 * time.Millisecond):
	}

	h.release()
	if err := <-hashed; err != nil {
		t.Fatal(err)
	}
	if got, want := len(h.slots), cap(h.slots)-1; got != want {
		t.Fatalf("expected the finished hash to give its slot back: %d taken, want %d", got, want)
	}
}
