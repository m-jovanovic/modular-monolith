package main

import (
	"context"
	"encoding/json"
	"net/http"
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
