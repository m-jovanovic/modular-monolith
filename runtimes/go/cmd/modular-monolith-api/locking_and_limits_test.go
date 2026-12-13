package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
)

// TestRowLocksUniqueRacesAndLimits covers the locked Catalog and role-change commands, unique-index races that
// must answer 409, the request body limit, price and currency defaults, and stock rejections of many lines.
func TestRowLocksUniqueRacesAndLimits(t *testing.T) {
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

	productStatus := func(id string) (string, string, string) {
		var p struct {
			Status    string          `json:"status"`
			Currency  string          `json:"currency"`
			UnitPrice json.RawMessage `json:"unitPrice"`
		}
		_ = json.Unmarshal(doJSON(t, app.Handler, http.MethodGet, "/api/catalog/products/"+id, "", nil).Body.Bytes(), &p)
		return p.Status, p.Currency, string(p.UnitPrice)
	}

	t.Run("CatalogCommandsWaitForTheProductRowLock", func(t *testing.T) {
		productID := w.createProduct(0)
		// A discontinue that started first holds the row and commits while the price update waits for it.
		code := whileHolding(t, ctx, pool, "%FROM catalog.products%FOR UPDATE",
			[]string{fmt.Sprintf("UPDATE catalog.products SET status = 'Discontinued' WHERE id = '%s'", productID)},
			func() int {
				return doJSON(t, app.Handler, http.MethodPut, "/api/catalog/products/"+productID+"/price", w.catalog,
					map[string]any{"unitPrice": 99.99}).Code
			})
		if code != http.StatusBadRequest {
			t.Fatalf("a price update after a discontinue must be refused, got %d", code)
		}
		if status, _, price := productStatus(productID); status != "Discontinued" || price != "12.50" {
			t.Fatalf("expected the product to stay discontinued at 12.50, got %s at %s", status, price)
		}
	})

	t.Run("RoleChangeLocksTheUserAndWritesOnlyRoles", func(t *testing.T) {
		email := "role-" + short() + "@example.com"
		reg := doJSON(t, app.Handler, http.MethodPost, "/api/users/register", "", map[string]string{
			"email": email, "password": "Passw0rd!", "firstName": "Ada", "lastName": "Before",
		})
		userID := w.id(reg.Body.Bytes(), "userId")
		if reg.Code != http.StatusCreated || userID == "" {
			t.Fatalf("register: %d %s", reg.Code, reg.Body.String())
		}
		// A profile update that started first holds the row and commits a new name while the role change waits.
		code := whileHolding(t, ctx, pool, "%FROM users.users%FOR UPDATE",
			[]string{fmt.Sprintf("UPDATE users.users SET last_name = 'After' WHERE id = '%s'", userID)},
			func() int {
				return doJSON(t, app.Handler, http.MethodPut, "/api/users/"+userID+"/role", w.admin,
					map[string]string{"roleName": "WarehouseOperator"}).Code
			})
		if code != http.StatusNoContent {
			t.Fatalf("expected 204 role change, got %d", code)
		}
		var lastName, role string
		if err := pool.QueryRow(ctx, `SELECT u.last_name, r.role_name FROM users.users u
			JOIN users.user_roles r ON r.user_id = u.id WHERE u.id = $1`, userID).Scan(&lastName, &role); err != nil {
			t.Fatal(err)
		}
		if lastName != "After" || role != "WarehouseOperator" {
			t.Fatalf("expected the new name and the new role, got %q and %q", lastName, role)
		}
	})

	t.Run("UniqueIndexRacesAnswerConflict", func(t *testing.T) {
		now := time.Now().UTC()
		slug := "race-" + short()
		code := whileHolding(t, ctx, pool, "%INSERT INTO catalog.categories%",
			[]string{fmt.Sprintf(`INSERT INTO catalog.categories (id, slug, name, description, created_at_utc)
				VALUES ('%s', '%s', 'Held', '', '%s')`, uuid.New(), slug, now.Format(time.RFC3339Nano))},
			func() int {
				return doJSON(t, app.Handler, http.MethodPost, "/api/catalog/categories", w.catalog,
					map[string]string{"slug": slug, "name": "Race"}).Code
			})
		if code != http.StatusConflict {
			t.Fatalf("a category slug taken concurrently must answer 409, got %d", code)
		}

		sku := "RACE-" + strings.ToUpper(short())
		code = whileHolding(t, ctx, pool, "%INSERT INTO catalog.products%",
			[]string{fmt.Sprintf(`INSERT INTO catalog.products (id, category_id, sku, name, description, unit_price, currency,
				weight_grams, status, created_at_utc, updated_at_utc)
				VALUES ('%s', '%s', '%s', 'Held', '', 1, 'USD', 1, 'Draft', '%[4]s', '%[4]s')`,
				uuid.New(), w.categoryID, sku, now.Format(time.RFC3339Nano))},
			func() int {
				return doJSON(t, app.Handler, http.MethodPost, "/api/catalog/products", w.catalog, map[string]any{
					"categoryId": w.categoryID, "sku": sku, "name": "Race", "unitPrice": 1, "weightGrams": 1,
				}).Code
			})
		if code != http.StatusConflict {
			t.Fatalf("a SKU taken concurrently must answer 409, got %d", code)
		}

		email := "race-" + short() + "@example.com"
		code = whileHolding(t, ctx, pool, "%INSERT INTO users.users%",
			[]string{heldUserSQL(uuid.New(), email, "local:"+short(), now)},
			func() int {
				return doJSON(t, app.Handler, http.MethodPost, "/api/users/register", "", map[string]string{
					"email": email, "password": "Passw0rd!", "firstName": "Race", "lastName": "Twin",
				}).Code
			})
		if code != http.StatusConflict {
			t.Fatalf("an email registered concurrently must answer 409, got %d", code)
		}
	})

	t.Run("ConcurrentFirstSignInProvisionsOneUser", func(t *testing.T) {
		identity := "oidc:" + short()
		holderID := uuid.New()
		var provisioned auth.UserPermissions
		var provisionErr error
		whileHolding(t, ctx, pool, "%INSERT INTO users.users%",
			[]string{
				heldUserSQL(holderID, "first-"+short()+"@example.com", identity, time.Now().UTC()),
				fmt.Sprintf("INSERT INTO users.user_roles (user_id, role_name) VALUES ('%s', 'Customer')", holderID),
			},
			func() int {
				res, err := app.Users.PermissionService.GetOrProvisionExternalUser(ctx, auth.ExternalIdentity{
					IdentityID: identity, Email: "second-" + short() + "@example.com", FirstName: "Grace", LastName: "Hopper",
				})
				provisionErr = err
				if err == nil && res.IsSuccess() {
					provisioned = res.Value()
				}
				return 0
			})
		if provisionErr != nil || provisioned.UserID != holderID {
			t.Fatalf("expected the user provisioned first (%s), got %s, %v", holderID, provisioned.UserID, provisionErr)
		}
	})

	t.Run("OversizedBodyIsRefusedWith413", func(t *testing.T) {
		body := `{"email":"` + strings.Repeat("a", 2<<20) + `@example.com","password":"x"}`
		req := httptest.NewRequest(http.MethodPost, "/api/users/login", bytes.NewReader([]byte(body)))
		req.Header.Set("Content-Type", "application/json")
		rec := httptest.NewRecorder()
		app.Handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusRequestEntityTooLarge || !strings.Contains(rec.Body.String(), "Request.TooLarge") {
			t.Fatalf("expected 413 Request.TooLarge, got %d %s", rec.Code, rec.Body.String())
		}
		long := doJSON(t, app.Handler, http.MethodPost, "/api/users/login", "", map[string]string{
			"email": strings.Repeat("a", 300) + "@example.com", "password": strings.Repeat("p", 200),
		})
		if long.Code != http.StatusBadRequest || !strings.Contains(long.Body.String(), "Email.MaxLength") ||
			!strings.Contains(long.Body.String(), "Password.MaxLength") {
			t.Fatalf("expected 400 with length errors for oversized credentials, got %d %s", long.Code, long.Body.String())
		}
	})

	t.Run("CurrencyDefaultsToUSDAndSubCentPricesAreRefused", func(t *testing.T) {
		rec := doJSON(t, app.Handler, http.MethodPost, "/api/catalog/products", w.catalog, map[string]any{
			"categoryId": w.categoryID, "sku": "USD-" + short(), "name": "No currency", "unitPrice": 10, "weightGrams": 1,
		})
		id := w.id(rec.Body.Bytes(), "productId")
		if rec.Code != http.StatusCreated {
			t.Fatalf("an omitted currency must default, got %d %s", rec.Code, rec.Body.String())
		}
		if _, currency, price := productStatus(id); currency != "USD" || price != "10.00" {
			t.Fatalf("expected USD 10.00, got %s %s", currency, price)
		}
		if rec := doJSON(t, app.Handler, http.MethodPost, "/api/catalog/products", w.catalog, map[string]any{
			"categoryId": w.categoryID, "sku": "EMP-" + short(), "name": "Empty currency", "unitPrice": 10, "currency": "", "weightGrams": 1,
		}); rec.Code != http.StatusBadRequest {
			t.Fatalf("an explicit empty currency must be refused, got %d", rec.Code)
		}
		if rec := doJSON(t, app.Handler, http.MethodPost, "/api/catalog/products", w.catalog, map[string]any{
			"categoryId": w.categoryID, "sku": "SUB-" + short(), "name": "Sub cent", "unitPrice": 0.004, "weightGrams": 1,
		}); rec.Code != http.StatusBadRequest || !strings.Contains(rec.Body.String(), "UnitPrice.GreaterThan") {
			t.Fatalf("a price that rounds to 0.00 must be a 400, got %d %s", rec.Code, rec.Body.String())
		}
		if rec := doJSON(t, app.Handler, http.MethodPut, "/api/catalog/products/"+id+"/price", w.catalog,
			map[string]any{"unitPrice": 0.004}); rec.Code != http.StatusBadRequest {
			t.Fatalf("a price update that rounds to 0.00 must be a 400, got %d", rec.Code)
		}
	})

	t.Run("StockRejectionOfManyLinesIsStored", func(t *testing.T) {
		items := make([]map[string]any, 0, 30)
		for range 30 {
			items = append(items, map[string]any{"productId": w.createProduct(0), "quantity": 5})
		}
		w.flush()
		rec := doJSON(t, app.Handler, http.MethodPost, "/api/orders", w.buyer, map[string]any{
			"shippingStreet": "1 Main", "shippingCity": "Austin", "shippingCountry": "USA", "shippingPostalCode": "78701",
			"items": items,
		})
		orderID := w.id(rec.Body.Bytes(), "orderId")
		if rec.Code != http.StatusCreated {
			t.Fatalf("place order: %d %s", rec.Code, rec.Body.String())
		}
		var order struct {
			Status          string `json:"status"`
			RejectionReason string `json:"rejectionReason"`
		}
		waitUntil(t, 20*time.Second, func() bool {
			w.flush()
			_ = json.Unmarshal(doJSON(t, app.Handler, http.MethodGet, "/api/orders/"+orderID, w.buyer, nil).Body.Bytes(), &order)
			return order.Status == "StockRejected"
		}, "the order to be rejected for stock")
		if !strings.HasSuffix(order.RejectionReason, "more lines cannot be reserved.") || len([]rune(order.RejectionReason)) > 1000 {
			t.Fatalf("expected a summarised rejection reason, got %q", order.RejectionReason)
		}

		tooMany := make([]map[string]any, 101)
		for i := range tooMany {
			tooMany[i] = map[string]any{"productId": uuid.NewString(), "quantity": 1}
		}
		if rec := doJSON(t, app.Handler, http.MethodPost, "/api/orders", w.buyer, map[string]any{
			"shippingStreet": "1 Main", "shippingCity": "Austin", "shippingCountry": "USA", "shippingPostalCode": "78701",
			"items": tooMany,
		}); rec.Code != http.StatusBadRequest || !strings.Contains(rec.Body.String(), "Items.MaxLength") {
			t.Fatalf("an order of 101 lines must be refused, got %d %s", rec.Code, rec.Body.String())
		}
	})

	t.Run("WorkersStopBeforeThePoolCloses", func(t *testing.T) {
		cancel()
		stopped := make(chan struct{})
		go func() {
			app.waitForWorkers(5 * time.Second)
			close(stopped)
		}()
		select {
		case <-stopped:
		case <-time.After(15 * time.Second):
			t.Fatal("the outbox workers and telemetry did not stop after the application context was cancelled")
		}
	})
}

func heldUserSQL(id uuid.UUID, email, identityID string, now time.Time) string {
	return fmt.Sprintf(`INSERT INTO users.users (id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc)
		VALUES ('%s', '%s', 'Held', 'Row', NULL, '%s', true, '%s')`, id, email, identityID, now.Format(time.RFC3339Nano))
}

// whileHolding runs statements in a transaction that another request must wait for, starts request, waits until
// a statement matching waitingQuery is blocked on a lock, commits, and returns the request's result.
func whileHolding(t *testing.T, ctx context.Context, pool *pgxpool.Pool, waitingQuery string, statements []string, request func() int) int {
	t.Helper()
	tx, err := pool.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = tx.Rollback(ctx) }()
	for _, sql := range statements {
		if _, err := tx.Exec(ctx, sql); err != nil {
			t.Fatalf("%s: %v", sql, err)
		}
	}
	result := make(chan int, 1)
	go func() { result <- request() }()
	waitUntil(t, 10*time.Second, func() bool {
		var waiting int
		_ = pool.QueryRow(ctx, `SELECT COUNT(*)::int FROM pg_stat_activity
			WHERE wait_event_type = 'Lock' AND query LIKE $1`, waitingQuery).Scan(&waiting)
		return waiting == 1
	}, "a request to wait for the held row ("+waitingQuery+")")
	if err := tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}
	return <-result
}
