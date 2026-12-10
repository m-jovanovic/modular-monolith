package main

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"regexp"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/outbox"
	ordcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/contracts"
	shpcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/contracts"
	shpdatabase "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/database"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

// TestReviewHardening covers idempotent order placement, the cancel/dispatch race, concurrent shipment
// transitions, message retention and the customer permission set.
func TestReviewHardening(t *testing.T) {
	dbURL := os.Getenv("APP_TEST_DATABASE_URL")
	if dbURL == "" {
		t.Skip("APP_TEST_DATABASE_URL not set")
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	pool, err := connectPoolWithRetry(ctx, dbURL, 10*time.Second)
	if err != nil {
		t.Fatalf("connectPoolWithRetry failed: %v", err)
	}
	defer pool.Close()
	resetAllSchemas(t, ctx, pool)
	cfg := baseTestConfig(dbURL)
	cfg.EventBusTransport = "InMemory"
	cfg.OutboxRetentionDays = 7
	app, err := newApp(ctx, pool, cfg)
	if err != nil {
		t.Fatalf("newApp failed: %v", err)
	}
	flushAllOutboxesAndBus(t, ctx, app)
	w := newFaultWorkload(t, ctx, app)

	placeOrder := func(productID, key string, quantity int) (int, string) {
		body, _ := json.Marshal(map[string]any{
			"recipientName": "Dock", "shippingStreet": "1 Main", "shippingCity": "Austin", "shippingCountry": "USA",
			"shippingPostalCode": "78701", "items": []map[string]any{{"productId": productID, "quantity": quantity}},
		})
		req := httptest.NewRequest(http.MethodPost, "/api/orders", bytes.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Authorization", "Bearer "+w.buyer)
		if key != "" {
			req.Header.Set("Idempotency-Key", key)
		}
		rec := httptest.NewRecorder()
		app.Handler.ServeHTTP(rec, req)
		return rec.Code, w.id(rec.Body.Bytes(), "orderId")
	}
	stockOf := func(productID string) (int, int) {
		var item struct {
			OnHand   int `json:"quantityOnHand"`
			Reserved int `json:"quantityReserved"`
		}
		_ = json.Unmarshal(doJSON(t, app.Handler, http.MethodGet, "/api/inventory/stock/"+productID, "", nil).Body.Bytes(), &item)
		return item.OnHand, item.Reserved
	}

	t.Run("IdempotencyKey", func(t *testing.T) {
		productID := w.createProduct(10)
		key := "checkout-" + uuid.NewString()
		ids := make([]string, 4)
		var wg sync.WaitGroup
		for i := range ids {
			wg.Add(1)
			go func(i int) {
				defer wg.Done()
				code, id := placeOrder(productID, key, 1)
				if code != http.StatusCreated {
					t.Errorf("expected 201, got %d", code)
				}
				ids[i] = id
			}(i)
		}
		wg.Wait()
		for _, id := range ids {
			if id == "" || id != ids[0] {
				t.Fatalf("expected one order for one key, got %v", ids)
			}
		}
		var count int
		if err := pool.QueryRow(ctx, "SELECT COUNT(*)::int FROM orders.orders WHERE idempotency_key = $1", key).Scan(&count); err != nil || count != 1 {
			t.Fatalf("expected one stored order, got %d (%v)", count, err)
		}
		if code, other := placeOrder(productID, key+"-2", 1); code != http.StatusCreated || other == ids[0] {
			t.Fatalf("a new key must place a new order, got %d %s", code, other)
		}
		if code, _ := placeOrder(productID, strings.Repeat("k", 101), 1); code != http.StatusBadRequest {
			t.Fatalf("expected 400 for an oversized key, got %d", code)
		}
		var order struct {
			OrderNumber string `json:"orderNumber"`
		}
		_ = json.Unmarshal(doJSON(t, app.Handler, http.MethodGet, "/api/orders/"+ids[0], w.buyer, nil).Body.Bytes(), &order)
		if !regexp.MustCompile(`^ORD-\d{8}-[0-9A-F]{12}$`).MatchString(order.OrderNumber) {
			t.Fatalf("unexpected order number %q", order.OrderNumber)
		}
	})

	t.Run("CancelRefusedOncePickingStarts", func(t *testing.T) {
		productID := w.createProduct(4)
		code, orderID := placeOrder(productID, "", 2)
		if code != http.StatusCreated {
			t.Fatalf("place order: %d", code)
		}
		flushAllOutboxesAndBus(t, ctx, app)
		var shipments domain.PagedList[struct {
			ID             string `json:"id"`
			OrderID        string `json:"orderId"`
			ShipmentNumber string `json:"shipmentNumber"`
		}]
		_ = json.Unmarshal(doJSON(t, app.Handler, http.MethodGet, "/api/shipments?pageSize=100", w.warehouse, nil).Body.Bytes(), &shipments)
		shipmentID := ""
		for _, s := range shipments.Items {
			if s.OrderID == orderID {
				shipmentID = s.ID
				if !regexp.MustCompile(`^SHP-\d{8}-[0-9A-F]{12}$`).MatchString(s.ShipmentNumber) {
					t.Fatalf("unexpected shipment number %q", s.ShipmentNumber)
				}
			}
		}
		if shipmentID == "" {
			t.Fatal("no shipment for the order")
		}
		if rec := doJSON(t, app.Handler, http.MethodPost, "/api/shipments/"+shipmentID+"/start-picking", w.warehouse, nil); rec.Code != http.StatusNoContent {
			t.Fatalf("start picking: %d %s", rec.Code, rec.Body.String())
		}
		flushAllOutboxesAndBus(t, ctx, app)
		rec := doJSON(t, app.Handler, http.MethodPost, "/api/orders/"+orderID+"/cancel", w.buyer, map[string]string{"reason": "Changed my mind"})
		if rec.Code != http.StatusConflict || !strings.Contains(rec.Body.String(), "Orders.FulfilmentStarted") {
			t.Fatalf("expected 409 Orders.FulfilmentStarted, got %d %s", rec.Code, rec.Body.String())
		}
		if rec := doJSON(t, app.Handler, http.MethodPost, "/api/shipments/"+shipmentID+"/dispatch", w.warehouse, map[string]any{"carrier": "DHL"}); rec.Code != http.StatusNoContent {
			t.Fatalf("dispatch: %d %s", rec.Code, rec.Body.String())
		}
		flushAllOutboxesAndBus(t, ctx, app)
		if onHand, reserved := stockOf(productID); onHand != 2 || reserved != 0 {
			t.Fatalf("expected 2 on hand and 0 reserved after dispatch, got %d/%d", onHand, reserved)
		}
	})

	t.Run("ShipmentTransitionThatLosesARaceIsRefused", func(t *testing.T) {
		productID := w.createProduct(4)
		code, orderID := placeOrder(productID, "", 1)
		if code != http.StatusCreated {
			t.Fatalf("place order: %d", code)
		}
		flushAllOutboxesAndBus(t, ctx, app)
		var shipmentID uuid.UUID
		if err := pool.QueryRow(ctx, "SELECT id FROM shipments.shipments WHERE order_id = $1", orderID).Scan(&shipmentID); err != nil {
			t.Fatalf("no shipment for the order: %v", err)
		}
		base := "/api/shipments/" + shipmentID.String()
		raised := func(eventType string) int {
			var count int
			if err := pool.QueryRow(ctx,
				"SELECT COUNT(*)::int FROM shipments.outbox_messages WHERE type = $1 AND content->>'shipmentId' = $2",
				eventType+".v1", shipmentID.String()).Scan(&count); err != nil {
				t.Fatal(err)
			}
			return count
		}

		// Another request starts picking between this one's read and its write: the stale write must not land.
		db := shpdatabase.NewDB(pool, outbox.NewSignal())
		res, err := db.ChangeShipment(ctx, shipmentID, func(sh *shpdomain.Shipment) domain.Result[struct{}] {
			if rec := doJSON(t, app.Handler, http.MethodPost, base+"/start-picking", w.warehouse, nil); rec.Code != http.StatusNoContent {
				t.Errorf("start picking: %d %s", rec.Code, rec.Body.String())
			}
			return sh.MarkPacked(time.Now())
		})
		if err != nil || !res.IsFailure() || res.Error().Code != "Shipments.ChangedConcurrently" || res.Error().Type != domain.ErrorTypeConflict {
			t.Fatalf("expected the 409 Shipments.ChangedConcurrently conflict, got %+v (%v)", res, err)
		}
		if count := raised(shpdomain.EventTypeShipmentFulfilmentStarted); count != 1 {
			t.Fatalf("expected fulfilment to start once, got %d events", count)
		}

		// Several operators dispatch the same shipment at once: one wins and raises the event, the rest get 409.
		codes := make([]int, 6)
		var wg sync.WaitGroup
		for i := range codes {
			wg.Add(1)
			go func(i int) {
				defer wg.Done()
				codes[i] = doJSON(t, app.Handler, http.MethodPost, base+"/dispatch", w.warehouse, map[string]any{"carrier": "DHL"}).Code
			}(i)
		}
		wg.Wait()
		dispatched := 0
		for _, code := range codes {
			switch code {
			case http.StatusNoContent:
				dispatched++
			case http.StatusConflict:
			default:
				t.Errorf("unexpected dispatch status %d", code)
			}
		}
		if count := raised(shpdomain.EventTypeShipmentDispatched); dispatched != 1 || count != 1 {
			t.Fatalf("expected one dispatch and one event, got %d dispatches (%v) and %d events", dispatched, codes, count)
		}
		flushAllOutboxesAndBus(t, ctx, app)
		if onHand, reserved := stockOf(productID); onHand != 3 || reserved != 0 {
			t.Fatalf("expected 3 on hand and 0 reserved after one dispatch, got %d/%d", onHand, reserved)
		}

		// A transition whose write fails is an opaque server error, and it works again once the fault is gone.
		installFaultFunction(t, ctx, pool, "shipments")
		mustExec(t, ctx, pool, "CREATE TRIGGER zz_injected_fault BEFORE UPDATE ON shipments.shipments FOR EACH STATEMENT EXECUTE FUNCTION shipments.zz_injected_fault()")
		rec := doJSON(t, app.Handler, http.MethodPost, base+"/deliver", w.warehouse, nil)
		mustExec(t, ctx, pool, "DROP TRIGGER zz_injected_fault ON shipments.shipments")
		mustExec(t, ctx, pool, "DROP FUNCTION shipments.zz_injected_fault()")
		if rec.Code != http.StatusInternalServerError || strings.Contains(rec.Body.String(), injectedFault) {
			t.Fatalf("expected an opaque 500, got %d %s", rec.Code, rec.Body.String())
		}
		if rec := doJSON(t, app.Handler, http.MethodPost, base+"/deliver", w.warehouse, nil); rec.Code != http.StatusNoContent {
			t.Fatalf("deliver: %d %s", rec.Code, rec.Body.String())
		}
	})

	t.Run("DispatchAfterReleaseTakesOnlyOnHandStock", func(t *testing.T) {
		productID := w.createProduct(10)
		now := time.Now().UTC()
		publish := func(evt ...any) {
			for _, e := range evt {
				var err error
				switch v := e.(type) {
				case ordcontracts.OrderPlacedIntegrationEvent:
					err = app.Bus.Publish(ctx, v)
				case ordcontracts.OrderCancelledIntegrationEvent:
					err = app.Bus.Publish(ctx, v)
				case shpcontracts.ShipmentDispatchedIntegrationEvent:
					err = app.Bus.Publish(ctx, v)
				}
				if err != nil {
					t.Fatal(err)
				}
				flushAllOutboxesAndBus(t, ctx, app)
			}
		}
		placed := func(orderID uuid.UUID, quantity int) ordcontracts.OrderPlacedIntegrationEvent {
			return ordcontracts.OrderPlacedIntegrationEvent{
				ID: uuid.New(), OccurredAtUTC: now, OrderID: orderID, OrderNumber: "ORD-RACE", CustomerID: uuid.New(),
				CustomerName: "Race", CustomerEmail: "race@example.com", ShippingStreet: "1 Main", ShippingCity: "Austin",
				ShippingCountry: "USA", ShippingPostalCode: "78701",
				Items: []ordcontracts.OrderLineItemContract{{ProductID: uuid.MustParse(productID), SKU: "RACE", ProductName: "Race", Quantity: quantity, UnitPrice: domain.MustMoney("1")}},
			}
		}
		cancelled, other := uuid.New(), uuid.New()
		publish(placed(cancelled, 3), placed(other, 4))
		publish(ordcontracts.OrderCancelledIntegrationEvent{ID: uuid.New(), OccurredAtUTC: now, OrderID: cancelled, Reason: "late"})
		dispatched := shpcontracts.ShipmentDispatchedIntegrationEvent{ID: uuid.New(), OccurredAtUTC: now, ShipmentID: uuid.New(), ShipmentNumber: "SHP-RACE", OrderID: cancelled, Carrier: "DHL"}
		publish(dispatched)
		dispatched.ID = uuid.New()
		publish(dispatched)
		if onHand, reserved := stockOf(productID); onHand != 7 || reserved != 4 {
			t.Fatalf("expected 7 on hand and the other order's 4 still reserved, got %d/%d", onHand, reserved)
		}
	})

	t.Run("RetentionPurgesOnlyExpiredMessages", func(t *testing.T) {
		expiredOutbox, freshOutbox, pending, expiredInbox, freshInbox := uuid.New(), uuid.New(), uuid.New(), uuid.New(), uuid.New()
		old := time.Now().UTC().AddDate(0, 0, -30)
		for _, stmt := range []struct {
			sql  string
			args []any
		}{
			{`INSERT INTO catalog.outbox_messages (id, type, content, occurred_on_utc, processed_on_utc, attempt_count)
			  VALUES ($1, 't', '{}', $4, $4, 0), ($2, 't', '{}', now(), now(), 0), ($3, 't', '{}', $4, NULL, 10)`, []any{expiredOutbox, freshOutbox, pending, old}},
			{`INSERT INTO catalog.outbox_message_consumers (outbox_message_id, name) VALUES ($1, 'c')`, []any{expiredOutbox}},
			{`INSERT INTO catalog.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc)
			  VALUES ($1, 't', '{}', $3, $3), ($2, 't', '{}', now(), now())`, []any{expiredInbox, freshInbox, old}},
			{`INSERT INTO catalog.inbox_message_consumers (inbox_message_id, name) VALUES ($1, 'c')`, []any{expiredInbox}},
		} {
			if _, err := pool.Exec(ctx, stmt.sql, stmt.args...); err != nil {
				t.Fatal(err)
			}
		}
		purged, err := app.Catalog.Outbox.PurgeExpired(ctx)
		if err != nil || purged < 2 {
			t.Fatalf("expected the two expired messages purged, got %d (%v)", purged, err)
		}
		var remaining int
		_ = pool.QueryRow(ctx, `SELECT
			(SELECT COUNT(*) FROM catalog.outbox_messages WHERE id = ANY($1)) +
			(SELECT COUNT(*) FROM catalog.inbox_messages WHERE id = ANY($1)) +
			(SELECT COUNT(*) FROM catalog.outbox_message_consumers WHERE outbox_message_id = ANY($1)) +
			(SELECT COUNT(*) FROM catalog.inbox_message_consumers WHERE inbox_message_id = ANY($1))`,
			[]uuid.UUID{expiredOutbox, freshOutbox, pending, expiredInbox, freshInbox}).Scan(&remaining)
		if remaining != 3 {
			t.Fatalf("expected only the fresh and pending messages left, got %d rows", remaining)
		}
		_, _ = pool.Exec(ctx, "DELETE FROM catalog.outbox_messages WHERE id = ANY($1)", []uuid.UUID{freshOutbox, pending})
	})

	// Subscribers keep the profile with the newest event timestamp, so the timestamp has to follow the order
	// in which updates of one user commit: it is read after the user's row is locked.
	t.Run("ProfileUpdateReadsItsTimestampUnderTheRowLock", func(t *testing.T) {
		var buyerID uuid.UUID
		if err := pool.QueryRow(ctx, "SELECT id FROM users.users WHERE email = 'buyer@example.com'").Scan(&buyerID); err != nil {
			t.Fatalf("read the buyer: %v", err)
		}
		// Another transaction holds the row, as an update of the same user that started first would.
		tx, err := pool.Begin(ctx)
		if err != nil {
			t.Fatal(err)
		}
		defer func() { _ = tx.Rollback(ctx) }()
		if _, err := tx.Exec(ctx, "SELECT id FROM users.users WHERE id = $1 FOR UPDATE", buyerID); err != nil {
			t.Fatal(err)
		}
		status := make(chan int, 1)
		go func() {
			status <- doJSON(t, app.Handler, http.MethodPut, "/api/users/me/profile", w.buyer, map[string]string{
				"firstName": "Riley", "lastName": "Locked",
			}).Code
		}()
		waitUntil(t, 10*time.Second, func() bool {
			var waiting int
			_ = pool.QueryRow(ctx, `SELECT COUNT(*)::int FROM pg_stat_activity
				WHERE wait_event_type = 'Lock' AND query LIKE '%FROM users.users%FOR UPDATE'`).Scan(&waiting)
			return waiting == 1
		}, "the profile update to wait for the user's row lock")
		released := time.Now().UTC()
		if err := tx.Commit(ctx); err != nil {
			t.Fatal(err)
		}
		if code := <-status; code != http.StatusNoContent {
			t.Fatalf("expected 204 profile update, got %d", code)
		}

		var email, occurredOnText string
		if err := pool.QueryRow(ctx, `
			SELECT content->>'email', content->>'occurredOnUtc' FROM users.outbox_messages
			WHERE type = 'UserProfileUpdatedDomainEvent.v1' AND content->>'userId' = $1 AND content->>'lastName' = 'Locked'`,
			buyerID.String()).Scan(&email, &occurredOnText); err != nil {
			t.Fatalf("read the profile-updated event: %v", err)
		}
		if email != "buyer@example.com" {
			t.Fatalf("expected the event to carry the user's email, got %q", email)
		}
		occurredOn, err := time.Parse(time.RFC3339Nano, occurredOnText)
		if err != nil || occurredOn.Before(released) {
			t.Fatalf("the event timestamp %q was read before the row lock was granted (released at %s): %v", occurredOnText, released, err)
		}

		flushAllOutboxesAndBus(t, ctx, app)
		var lastName string
		var profileUpdatedAt time.Time
		if err := pool.QueryRow(ctx, "SELECT last_name, profile_updated_at_utc FROM orders.customers WHERE id = $1", buyerID).
			Scan(&lastName, &profileUpdatedAt); err != nil {
			t.Fatalf("read the customer: %v", err)
		}
		if lastName != "Locked" || !profileUpdatedAt.Equal(occurredOn.Truncate(time.Microsecond)) {
			t.Fatalf("expected the customer to hold the update of %s, got %q updated at %s", occurredOn, lastName, profileUpdatedAt)
		}
	})

	t.Run("CustomersCannotReadInventoryMovements", func(t *testing.T) {
		if rec := doJSON(t, app.Handler, http.MethodGet, "/api/inventory/movements", w.buyer, nil); rec.Code != http.StatusForbidden {
			t.Fatalf("expected 403, got %d", rec.Code)
		}
	})
}
