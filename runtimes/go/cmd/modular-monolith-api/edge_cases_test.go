package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/url"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	catcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/contracts"
	invcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/contracts"
	ordcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/contracts"
	shpcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/contracts"
)

// TestWarehouseLoginAndPagingEdgeCases covers the guard rails that the main flow never reaches:
// receipts that would overflow or hit a discontinued product, orders for stock that was never provisioned,
// deactivated accounts and out-of-range paging.
func TestWarehouseLoginAndPagingEdgeCases(t *testing.T) {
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
	app, err := newApp(ctx, pool, cfg)
	if err != nil {
		t.Fatalf("newApp failed: %v", err)
	}
	flushAllOutboxesAndBus(t, ctx, app)

	w := newFaultWorkload(t, ctx, app)
	expect := func(method, path, token string, body any, status int, code string) []byte {
		t.Helper()
		rec := doJSON(t, app.Handler, method, path, token, body)
		if rec.Code != status || !strings.Contains(rec.Body.String(), code) {
			t.Fatalf("%s %s: expected %d %s, got %d %s", method, path, status, code, rec.Code, rec.Body.String())
		}
		return rec.Body.Bytes()
	}
	exec := func(sql string, args ...any) {
		t.Helper()
		if _, err := pool.Exec(ctx, sql, args...); err != nil {
			t.Fatalf("%s: %v", sql, err)
		}
	}

	t.Run("PurchaseOrderReceiptGuards", func(t *testing.T) {
		productID := w.createProduct(10)
		flushAllOutboxesAndBus(t, ctx, app)
		openOrder := func() string {
			body := expect(http.MethodPost, "/api/inventory/purchase-orders", w.warehouse,
				map[string]any{"productId": productID, "supplier": "Edge Supply", "quantity": 5}, http.StatusCreated, "purchaseOrderId")
			return w.id(body, "purchaseOrderId")
		}
		orderID := openOrder()
		receive := "/api/inventory/purchase-orders/" + orderID + "/receive"
		expect(http.MethodPost, receive, w.warehouse, "{bad", http.StatusBadRequest, "Request.InvalidJson")
		expect(http.MethodPost, "/api/inventory/purchase-orders/not-a-guid/receive", w.warehouse,
			map[string]any{"quantity": 1, "receiptReference": "ASN-1"}, http.StatusNotFound, "")

		// Stock is an int32 column: a receipt that would overflow it is refused.
		exec("UPDATE inventory.stock_items SET quantity_on_hand = 2147483646 WHERE product_id = $1", productID)
		expect(http.MethodPost, receive, w.warehouse, map[string]any{"quantity": 2, "receiptReference": "ASN-1"},
			http.StatusConflict, "Inventory.StockCapacityExceeded")
		exec("UPDATE inventory.stock_items SET quantity_on_hand = 10 WHERE product_id = $1", productID)

		// Once the catalog discontinues the product, open purchase orders can no longer be received.
		expect(http.MethodPost, "/api/catalog/products/"+productID+"/discontinue", w.catalog, nil, http.StatusNoContent, "")
		flushAllOutboxesAndBus(t, ctx, app)
		expect(http.MethodPost, receive, w.warehouse, map[string]any{"quantity": 2, "receiptReference": "ASN-2"},
			http.StatusConflict, "Inventory.ProductDiscontinued")
		expect(http.MethodPost, "/api/inventory/purchase-orders", w.warehouse,
			map[string]any{"productId": productID, "supplier": "Edge Supply", "quantity": 5}, http.StatusConflict, "Inventory.ProductDiscontinued")
	})

	t.Run("OrderForUnprovisionedStockIsRejected", func(t *testing.T) {
		productID := w.createProduct(10)
		flushAllOutboxesAndBus(t, ctx, app)
		exec("DELETE FROM inventory.stock_movements WHERE product_id = $1", productID)
		exec("DELETE FROM inventory.stock_items WHERE product_id = $1", productID)
		orderID := w.id(expect(http.MethodPost, "/api/orders", w.buyer, map[string]any{
			"shippingStreet": "1 Main", "shippingCity": "Austin", "shippingCountry": "USA", "shippingPostalCode": "78701",
			"items": []map[string]any{{"productId": productID, "quantity": 1}},
		}, http.StatusCreated, "orderId"), "orderId")
		flushAllOutboxesAndBus(t, ctx, app)
		body := expect(http.MethodGet, "/api/orders/"+orderID, w.buyer, nil, http.StatusOK, "StockRejected")
		if !strings.Contains(string(body), "has not been provisioned") {
			t.Fatalf("expected the rejection to name the missing stock: %s", body)
		}
	})

	t.Run("LoginGuards", func(t *testing.T) {
		expect(http.MethodPost, "/api/users/login", "", map[string]any{"email": "", "password": ""}, http.StatusBadRequest, "Email.")
		expect(http.MethodPost, "/api/users/login", "", map[string]any{"email": "nobody@example.com", "password": "Whatever!123"},
			http.StatusBadRequest, "Users.InvalidCredentials")
		expect(http.MethodPost, "/api/users/register", "", map[string]any{
			"email": "deactivated@example.com", "password": "Deactivated!123", "firstName": "Gone", "lastName": "Away",
		}, http.StatusCreated, "userId")
		exec("UPDATE users.users SET is_active = false WHERE email = 'deactivated@example.com'")
		expect(http.MethodPost, "/api/users/login", "", map[string]any{"email": "deactivated@example.com", "password": "Deactivated!123"},
			http.StatusBadRequest, "Users.Deactivated")
	})

	t.Run("PagingIsClamped", func(t *testing.T) {
		var page struct {
			Page     int `json:"page"`
			PageSize int `json:"pageSize"`
		}
		for query, want := range map[string]int{"page=0&pageSize=0": 1, "pageSize=1000": 100} {
			body := expect(http.MethodGet, "/api/catalog/products?"+query, w.admin, nil, http.StatusOK, "items")
			if json.Unmarshal(body, &page) != nil || page.Page != 1 || page.PageSize != want {
				t.Fatalf("products?%s: expected page 1 size %d, got %s", query, want, body)
			}
		}
		var orders struct {
			Items      []json.RawMessage `json:"items"`
			TotalCount int               `json:"totalCount"`
		}
		body := expect(http.MethodGet, "/api/orders?page=999", w.admin, nil, http.StatusOK, "items")
		if json.Unmarshal(body, &orders) != nil || len(orders.Items) != 0 || orders.TotalCount == 0 {
			t.Fatalf("a page past the end should be empty but keep the total: %s", body)
		}
		for query, want := range map[string]int{"limit=0": 1, "limit=1000": 200} {
			var movements []json.RawMessage
			body := expect(http.MethodGet, "/api/inventory/movements?"+query, w.warehouse, nil, http.StatusOK, "")
			if json.Unmarshal(body, &movements) != nil || len(movements) > want || len(movements) == 0 {
				t.Fatalf("movements?%s: expected 1..%d rows, got %d", query, want, len(movements))
			}
		}
	})

	// Each list puts only the filters that are set into its SQL. Every combination must select the same rows
	// as one statement that tests all filters unconditionally.
	t.Run("OptionalFiltersSelectTheSameRows", func(t *testing.T) {
		orderID := w.placeOrder(w.productID)
		flushAllOutboxesAndBus(t, ctx, app)
		count := func(sql string, args ...any) int {
			t.Helper()
			var n int
			if err := pool.QueryRow(ctx, sql, args...).Scan(&n); err != nil {
				t.Fatalf("%s: %v", sql, err)
			}
			return n
		}
		text := func(sql string, args ...any) string {
			t.Helper()
			var value string
			if err := pool.QueryRow(ctx, sql, args...).Scan(&value); err != nil {
				t.Fatalf("%s: %v", sql, err)
			}
			return value
		}
		optional := func(value string) *string {
			if value == "" {
				return nil
			}
			return &value
		}
		total := func(path, token string) int {
			t.Helper()
			var list struct {
				Items      []json.RawMessage `json:"items"`
				TotalCount int               `json:"totalCount"`
			}
			body := expect(http.MethodGet, path, token, nil, http.StatusOK, "items")
			if json.Unmarshal(body, &list) != nil || len(list.Items) != min(list.TotalCount, 100) {
				t.Fatalf("%s: the page does not match its total: %s", path, body)
			}
			return list.TotalCount
		}
		adminID := text("SELECT id::text FROM users.users WHERE email = 'admin@example.com'")
		buyerID := text("SELECT id::text FROM users.users WHERE email = 'buyer@example.com'")

		const productsSQL = `SELECT COUNT(*)::int FROM catalog.products p
			WHERE ($1::uuid IS NULL OR p.category_id = $1) AND ($2::text IS NULL OR p.status = $2)
			  AND ($3::text IS NULL OR p.name ILIKE $3 OR p.sku ILIKE $3)`
		for mask := range 8 {
			var category, status, pattern string
			params := url.Values{"pageSize": {"100"}}
			if mask&1 != 0 {
				category = w.categoryID
				params.Set("categoryId", category)
			}
			if mask&2 != 0 {
				status = "Active"
				params.Set("status", status)
			}
			if mask&4 != 0 {
				pattern = "%flt-%"
				params.Set("search", " flt- ")
			}
			path := "/api/catalog/products?" + params.Encode()
			want := count(productsSQL, optional(category), optional(status), optional(pattern))
			if got := total(path, ""); got != want || got == 0 {
				t.Fatalf("%s: expected %d products, got %d", path, want, got)
			}
		}
		if got := total("/api/catalog/products?search=no-such-"+short(), ""); got != 0 {
			t.Fatalf("a search that matches nothing returned %d products", got)
		}

		const ordersSQL = `SELECT COUNT(*)::int FROM orders.orders o
			WHERE ($1::uuid IS NULL OR o.customer_id = $1) AND ($2::text IS NULL OR o.status = $2)`
		for _, c := range []struct{ token, query, customer, status string }{
			{w.admin, "", "", ""},
			{w.admin, "status=Confirmed", "", "Confirmed"},
			{w.admin, "mineOnly=true", adminID, ""},
			{w.admin, "mineOnly=true&status=Confirmed", adminID, "Confirmed"},
			{w.buyer, "", buyerID, ""},
			{w.buyer, "status=Confirmed", buyerID, "Confirmed"},
		} {
			path := "/api/orders?pageSize=100&" + c.query
			want := count(ordersSQL, optional(c.customer), optional(c.status))
			if got := total(path, c.token); got != want || (c.customer != adminID && got == 0) {
				t.Fatalf("%s: expected %d orders, got %d", path, want, got)
			}
		}
		for token, customer := range map[string]string{w.admin: "", w.buyer: buyerID} {
			var overview struct {
				TotalOrders int `json:"totalOrders"`
			}
			body := expect(http.MethodGet, "/api/orders/overview", token, nil, http.StatusOK, "totalOrders")
			want := count(ordersSQL, optional(customer), nil)
			if json.Unmarshal(body, &overview) != nil || overview.TotalOrders != want || want == 0 {
				t.Fatalf("overview for customer %q: expected %d orders, got %s", customer, want, body)
			}
		}

		const shipmentsSQL = `SELECT COUNT(*)::int FROM shipments.shipments s
			WHERE ($1::text IS NULL OR s.status = $1) AND ($2::uuid IS NULL OR s.customer_id = $2)`
		for _, c := range []struct{ token, query, status, customer string }{
			{w.warehouse, "", "", ""},
			{w.warehouse, "status=Pending", "Pending", ""},
			{w.buyer, "", "", buyerID},
			{w.buyer, "status=Pending", "Pending", buyerID},
		} {
			path := "/api/shipments?pageSize=100&" + c.query
			want := count(shipmentsSQL, optional(c.status), optional(c.customer))
			if got := total(path, c.token); got != want || got == 0 {
				t.Fatalf("%s: expected %d shipments, got %d", path, want, got)
			}
		}
		if got := total("/api/shipments?pageSize=100&status=Delivered", w.buyer); got != count(shipmentsSQL, "Delivered", buyerID) {
			t.Fatalf("expected the buyer's delivered shipments only, got %d", got)
		}

		// One shipment: its owner and the warehouse can read it, another customer cannot.
		strangerEmail := "stranger-" + short() + "@example.com"
		expect(http.MethodPost, "/api/users/register", "", map[string]any{
			"email": strangerEmail, "password": "Stranger!123", "firstName": "Other", "lastName": "Customer",
		}, http.StatusCreated, "userId")
		stranger := loginAs(t, app.Handler, strangerEmail, "Stranger!123").AccessToken
		shipment := "/api/shipments/" + text("SELECT id::text FROM shipments.shipments WHERE order_id = $1", orderID)
		expect(http.MethodGet, shipment, w.warehouse, nil, http.StatusOK, orderID)
		expect(http.MethodGet, shipment, w.buyer, nil, http.StatusOK, orderID)
		expect(http.MethodGet, shipment, stranger, nil, http.StatusNotFound, "Shipments.NotFound")
		if got := total("/api/shipments?pageSize=100", stranger); got != 0 {
			t.Fatalf("a customer without shipments saw %d", got)
		}

		const movementsSQL = `SELECT COUNT(*)::int FROM (
			SELECT 1 FROM inventory.stock_movements m WHERE ($1::uuid IS NULL OR m.product_id = $1) LIMIT 200) page`
		for query, product := range map[string]string{"": "", "&productId=" + w.productID: w.productID} {
			var movements []struct {
				ProductID string `json:"productId"`
			}
			body := expect(http.MethodGet, "/api/inventory/movements?limit=200"+query, w.warehouse, nil, http.StatusOK, "")
			want := count(movementsSQL, optional(product))
			if json.Unmarshal(body, &movements) != nil || len(movements) != want || want == 0 {
				t.Fatalf("movements?%s: expected %d rows, got %s", query, want, body)
			}
			for _, movement := range movements {
				if product != "" && movement.ProductID != product {
					t.Fatalf("movements?%s returned a movement of product %s", query, movement.ProductID)
				}
			}
		}

		const stockSQL = `SELECT COUNT(*)::int FROM inventory.stock_items s
			WHERE (NOT $1 OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))`
		exec("UPDATE inventory.stock_items SET reorder_threshold = quantity_on_hand WHERE product_id = $1", w.createProduct(10))
		all, low := total("/api/inventory/stock?pageSize=100", w.warehouse), total("/api/inventory/stock?pageSize=100&lowStockOnly=true", w.warehouse)
		if all != count(stockSQL, false) || low != count(stockSQL, true) || low == 0 || low >= all {
			t.Fatalf("expected %d stock items and %d low ones, got %d and %d", count(stockSQL, false), count(stockSQL, true), all, low)
		}
	})

	t.Run("EventHandlersTolerateRepeatsAndUnknownOrders", func(t *testing.T) {
		publish := func(events ...eventbus.IntegrationEvent) {
			t.Helper()
			for _, evt := range events {
				if err := app.Bus.Publish(ctx, evt); err != nil {
					t.Fatalf("publish %T: %v", evt, err)
				}
			}
			flushAllOutboxesAndBus(t, ctx, app)
		}
		now := time.Now().UTC()
		stranger := uuid.New()
		// Events about an order nobody knows change nothing and do not dead-letter.
		publish(
			shpcontracts.ShipmentDispatchedIntegrationEvent{ID: uuid.New(), OccurredAtUTC: now, ShipmentID: uuid.New(), OrderID: stranger, Carrier: "DHL"},
			shpcontracts.ShipmentDeliveredIntegrationEvent{ID: uuid.New(), OccurredAtUTC: now, ShipmentID: uuid.New(), OrderID: stranger, DeliveredAtUTC: now},
			invcontracts.OrderStockRejectedIntegrationEvent{ID: uuid.New(), OccurredAtUTC: now, OrderID: stranger, Reason: "none"},
			ordcontracts.OrderCancelledIntegrationEvent{ID: uuid.New(), OccurredAtUTC: now, OrderID: stranger, Reason: "none"},
		)

		// An order for two products, placed without a recipient name: the customer's name is used, and a
		// repeated OrderPlaced (a new event for the same order) does not reserve twice.
		first, second := w.createProduct(10), w.createProduct(10)
		flushAllOutboxesAndBus(t, ctx, app)
		orderID := uuid.New()
		line := func(id string) ordcontracts.OrderLineItemContract {
			return ordcontracts.OrderLineItemContract{ProductID: uuid.MustParse(id), SKU: "EDGE", ProductName: "Edge", Quantity: 1, UnitPrice: domain.MustMoney("12.50")}
		}
		placed := ordcontracts.OrderPlacedIntegrationEvent{
			ID: uuid.New(), OccurredAtUTC: now, OrderID: orderID, OrderNumber: "ORD-EDGE-1", CustomerID: uuid.New(),
			CustomerName: "Edge Customer", CustomerEmail: "edge@example.com", ShippingStreet: "1 Main", ShippingCity: "Austin",
			ShippingCountry: "USA", ShippingPostalCode: "78701", Items: []ordcontracts.OrderLineItemContract{line(second), line(first)},
		}
		publish(placed)
		placed.ID = uuid.New()
		publish(placed)
		var shipments struct {
			Items []struct {
				OrderID       string `json:"orderId"`
				RecipientName string `json:"recipientName"`
			} `json:"items"`
		}
		_ = json.Unmarshal(expect(http.MethodGet, "/api/shipments?pageSize=100", w.warehouse, nil, http.StatusOK, ""), &shipments)
		found := 0
		for _, shipment := range shipments.Items {
			if shipment.OrderID == orderID.String() {
				found++
				if shipment.RecipientName != "Edge Customer" {
					t.Fatalf("expected the customer's name as recipient, got %q", shipment.RecipientName)
				}
			}
		}
		if found != 1 {
			t.Fatalf("expected exactly one shipment for the order, got %d", found)
		}
		stock := func(id string) int {
			var item struct {
				Reserved int `json:"quantityReserved"`
			}
			_ = json.Unmarshal(expect(http.MethodGet, "/api/inventory/stock/"+id, w.warehouse, nil, http.StatusOK, ""), &item)
			return item.Reserved
		}
		if stock(first) != 1 || stock(second) != 1 {
			t.Fatalf("expected one reserved unit per product, got %d and %d", stock(first), stock(second))
		}

		// A repeated ProductPublished (a new event for a provisioned product) keeps the existing stock.
		publish(catcontracts.ProductPublishedIntegrationEvent{
			ID: uuid.New(), OccurredAtUTC: now, ProductID: uuid.MustParse(first), SKU: "EDGE", Name: "Edge",
			UnitPrice: domain.MustMoney("12.50"), Currency: "USD",
		})
		var item struct {
			OnHand int `json:"quantityOnHand"`
		}
		_ = json.Unmarshal(expect(http.MethodGet, "/api/inventory/stock/"+first, w.warehouse, nil, http.StatusOK, ""), &item)
		if item.OnHand != 10 {
			t.Fatalf("a repeated ProductPublished changed the stock to %d", item.OnHand)
		}

		// Cancelling twice releases once.
		cancelled := ordcontracts.OrderCancelledIntegrationEvent{ID: uuid.New(), OccurredAtUTC: now, OrderID: orderID, Reason: "edge"}
		publish(cancelled)
		cancelled.ID = uuid.New()
		publish(cancelled)
		if stock(first) != 0 || stock(second) != 0 {
			t.Fatalf("expected the reservation to be released once, got %d and %d", stock(first), stock(second))
		}
		if dead := app.Diagnostics.DeadLetters(); len(dead) != 0 {
			t.Fatalf("expected no dead letters, got %+v", dead)
		}
	})

	// Shipment events are not handled in the order they were raised, and Orders may not have handled the
	// stock reservation yet when they arrive.
	t.Run("OrdersToleratesShipmentEventsInAnyOrder", func(t *testing.T) {
		publish := func(evt eventbus.IntegrationEvent) {
			t.Helper()
			if err := app.Bus.Publish(ctx, evt); err != nil {
				t.Fatalf("publish %T: %v", evt, err)
			}
			flushAllOutboxesAndBus(t, ctx, app)
		}
		expectOrder := func(orderID uuid.UUID, status, carrier, trackingCode string, fulfilmentStarted bool) time.Time {
			t.Helper()
			var gotStatus, gotCarrier, gotTrackingCode string
			var gotFulfilmentStarted bool
			var updatedAt time.Time
			if err := pool.QueryRow(ctx,
				`SELECT status, COALESCE(carrier, ''), COALESCE(tracking_code, ''), fulfilment_started_at_utc IS NOT NULL, updated_at_utc
				 FROM orders.orders WHERE id = $1`, orderID).Scan(&gotStatus, &gotCarrier, &gotTrackingCode, &gotFulfilmentStarted, &updatedAt); err != nil {
				t.Fatalf("read order: %v", err)
			}
			if gotStatus != status || gotCarrier != carrier || gotTrackingCode != trackingCode || gotFulfilmentStarted != fulfilmentStarted {
				t.Fatalf("expected order %s/%q/%q/fulfilment started %t, got %s/%q/%q/%t",
					status, carrier, trackingCode, fulfilmentStarted, gotStatus, gotCarrier, gotTrackingCode, gotFulfilmentStarted)
			}
			return updatedAt
		}
		placeConfirmedOrder := func() uuid.UUID {
			t.Helper()
			orderID, err := uuid.Parse(w.placeOrder(w.productID))
			if err != nil {
				t.Fatalf("place order: %v", err)
			}
			flushAllOutboxesAndBus(t, ctx, app)
			expectOrder(orderID, "Confirmed", "", "", false)
			return orderID
		}
		now := time.Now().UTC()
		shipmentID := uuid.New()
		delivered := func(orderID uuid.UUID) shpcontracts.ShipmentDeliveredIntegrationEvent {
			return shpcontracts.ShipmentDeliveredIntegrationEvent{ID: uuid.New(), OccurredAtUTC: now, ShipmentID: shipmentID, OrderID: orderID, DeliveredAtUTC: now}
		}
		dispatched := func(orderID uuid.UUID, carrier, trackingCode string) shpcontracts.ShipmentDispatchedIntegrationEvent {
			return shpcontracts.ShipmentDispatchedIntegrationEvent{ID: uuid.New(), OccurredAtUTC: now, ShipmentID: shipmentID, OrderID: orderID, Carrier: carrier, TrackingCode: trackingCode}
		}

		// Delivered is handled before dispatched: the carrier and tracking code still reach the order, once.
		orderID := placeConfirmedOrder()
		publish(delivered(orderID))
		deliveredAt := expectOrder(orderID, "Delivered", "", "", false)
		publish(dispatched(orderID, "DHL", "TRK-LATE-1"))
		if updatedAt := expectOrder(orderID, "Delivered", "DHL", "TRK-LATE-1", false); !updatedAt.After(deliveredAt) {
			t.Fatalf("expected the late dispatch to move the updated timestamp past %s, got %s", deliveredAt, updatedAt)
		}
		publish(dispatched(orderID, "FedEx", "TRK-OTHER"))
		expectOrder(orderID, "Delivered", "DHL", "TRK-LATE-1", false)

		// Picking, delivery and dispatch are handled while the order is still PendingStock in Orders.
		orderID = placeConfirmedOrder()
		exec("UPDATE orders.orders SET status = 'PendingStock' WHERE id = $1", orderID)
		publish(shpcontracts.ShipmentFulfilmentStartedIntegrationEvent{ID: uuid.New(), OccurredAtUTC: now, ShipmentID: shipmentID, OrderID: orderID})
		expectOrder(orderID, "PendingStock", "", "", true)
		expect(http.MethodPost, "/api/orders/"+orderID.String()+"/cancel", w.buyer, map[string]string{"reason": "Changed my mind"}, http.StatusConflict, "Orders.FulfilmentStarted")
		publish(delivered(orderID))
		expectOrder(orderID, "Delivered", "", "", true)
		publish(dispatched(orderID, "DHL", "TRK-LATE-2"))
		expectOrder(orderID, "Delivered", "DHL", "TRK-LATE-2", true)
		if dead := app.Diagnostics.DeadLetters(); len(dead) != 0 {
			t.Fatalf("expected no dead letters, got %+v", dead)
		}
	})

	t.Run("UnreadableOutboxMessageIsRetriedAndRecorded", func(t *testing.T) {
		id := uuid.New()
		exec(`INSERT INTO catalog.outbox_messages (id, type, content, occurred_on_utc)
			VALUES ($1, 'ProductPublishedDomainEvent.v1', '[]', now())`, id)
		_ = app.Catalog.Outbox.ProcessPending(ctx)
		var attempts int
		var failure *string
		if err := pool.QueryRow(ctx, "SELECT attempt_count, error FROM catalog.outbox_messages WHERE id = $1", id).Scan(&attempts, &failure); err != nil {
			t.Fatalf("read outbox row: %v", err)
		}
		// The background processor may already have retried it up to Outbox__MaxAttempts.
		if attempts < 1 || attempts > cfg.OutboxMaxAttempts || failure == nil || *failure == "" {
			t.Fatalf("expected failed attempts with their error, got attempts=%d error=%v", attempts, failure)
		}
		exec("DELETE FROM catalog.outbox_messages WHERE id = $1", id)
	})
}
