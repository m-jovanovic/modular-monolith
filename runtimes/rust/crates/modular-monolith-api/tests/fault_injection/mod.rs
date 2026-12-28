//! Breaks one table at a time and drives every write endpoint, the event handlers and the outboxes through
//! it. Every failure must come back as a generic 500 ProblemDetails (never a panic, never the database's
//! message), and everything must work again once the fault is gone. Mirrors the Go runtime's fault test.

use std::time::Duration;

use modular_monolith_api::{build_app, ModularMonolithApp};
use reqwest::{Client, Method, StatusCode};
use serde_json::{json, Value};
use uuid::Uuid;

use super::{default_test_config, spawn_http_server, TestDatabase};

/// The message every injected database failure raises; it must never reach a client.
const INJECTED_FAULT: &str = "injected database fault";

/// Every table of a module. Each one is made to fail in turn, in the three ways of [`Fault`].
fn fault_tables(schema: &str) -> impl Iterator<Item = &'static str> {
    let tables: &[&str] = match schema {
        "users" => &[
            "users",
            "user_roles",
            "roles",
            "permissions",
            "role_permissions",
        ],
        "catalog" => &["categories", "products"],
        "inventory" => &[
            "stock_items",
            "stock_movements",
            "stock_reservations",
            "stock_reservation_lines",
            "cancelled_orders",
            "discontinued_products",
            "purchase_orders",
            "purchase_order_receipts",
        ],
        "orders" => &["customers", "orders", "order_items"],
        "shipments" => &["shipments", "shipment_items", "cancelled_orders"],
        _ => panic!("unknown module {schema}"),
    };
    tables.iter().copied().chain([
        "outbox_messages",
        "outbox_message_consumers",
        "inbox_messages",
        "inbox_message_consumers",
    ])
}

// One test per module, each on its own database, so that they run in parallel.

#[tokio::test]
#[ignore = "needs APP_TEST_DATABASE_URL"]
async fn users_faults_become_opaque_server_errors() {
    module_faults_become_opaque_server_errors("users").await;
}

#[tokio::test]
#[ignore = "needs APP_TEST_DATABASE_URL"]
async fn catalog_faults_become_opaque_server_errors() {
    module_faults_become_opaque_server_errors("catalog").await;
}

#[tokio::test]
#[ignore = "needs APP_TEST_DATABASE_URL"]
async fn inventory_faults_become_opaque_server_errors() {
    module_faults_become_opaque_server_errors("inventory").await;
}

#[tokio::test]
#[ignore = "needs APP_TEST_DATABASE_URL"]
async fn orders_faults_become_opaque_server_errors() {
    module_faults_become_opaque_server_errors("orders").await;
}

#[tokio::test]
#[ignore = "needs APP_TEST_DATABASE_URL"]
async fn shipments_faults_become_opaque_server_errors() {
    module_faults_become_opaque_server_errors("shipments").await;
}

/// How a table is made to fail.
#[derive(Clone, Copy)]
enum Fault {
    /// A statement trigger raises on every write.
    Writes,
    /// A deferred constraint trigger fails the transaction only at COMMIT.
    Commits,
    /// The table is renamed away, so every access fails.
    Unavailable,
}

/// The three kinds of fault run at the same time, each on a database of its own.
async fn module_faults_become_opaque_server_errors(schema: &str) {
    tokio::join!(
        faults_become_opaque_server_errors(schema, Fault::Writes, "writes"),
        faults_become_opaque_server_errors(schema, Fault::Commits, "commits"),
        faults_become_opaque_server_errors(schema, Fault::Unavailable, "unavailable"),
    );
}

async fn faults_become_opaque_server_errors(schema: &str, fault: Fault, name: &str) {
    let db = TestDatabase::create(&format!("{schema}_{name}")).await;

    let app = build_app(default_test_config(db.url.clone()))
        .await
        .expect("build_app");
    let (base, server) = spawn_http_server(app.router.clone()).await;
    let mut w = FaultWorkload::new(&app, base).await;

    let pool = app.pool.clone();
    exec(
        &pool,
        &format!(
            "CREATE FUNCTION {schema}.zz_injected_fault() RETURNS trigger \
             LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION '{INJECTED_FAULT}'; END $$"
        ),
    )
    .await;
    // A missing shipments table prevents the saga from creating a new shipment.
    // Keep one pending shipment so that even this fault can be exercised directly.
    let mut picking = String::new();
    if schema == "shipments" {
        let order = w.place_order(&w.product_id.clone()).await;
        w.flush().await;
        let shipment: Uuid =
            sqlx::query_scalar("SELECT id FROM shipments.shipments WHERE order_id = $1")
                .bind(Uuid::parse_str(&order).unwrap())
                .fetch_one(&pool)
                .await
                .unwrap();
        picking = format!("/api/shipments/{shipment}/start-picking");
    }
    for table in fault_tables(schema) {
        let name = format!("{schema}.{table}");
        let (step, inject, repair) = match fault {
            Fault::Writes => (
                format!("writes to {name} fail"),
                format!(
                    "CREATE TRIGGER zz_injected_fault BEFORE INSERT OR UPDATE OR DELETE ON {name} \
                     FOR EACH STATEMENT EXECUTE FUNCTION {schema}.zz_injected_fault()"
                ),
                format!("DROP TRIGGER zz_injected_fault ON {name}"),
            ),
            Fault::Commits => (
                format!("commits that touch {name} fail"),
                format!(
                    "CREATE CONSTRAINT TRIGGER zz_injected_fault AFTER INSERT OR UPDATE OR DELETE ON {name} \
                     DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION {schema}.zz_injected_fault()"
                ),
                format!("DROP TRIGGER zz_injected_fault ON {name}"),
            ),
            Fault::Unavailable => (
                format!("{name} is unavailable"),
                format!("ALTER TABLE {name} RENAME TO zz_{table}_unavailable"),
                format!("ALTER TABLE {schema}.zz_{table}_unavailable RENAME TO {table}"),
            ),
        };
        exec(&pool, &inject).await;
        // Only direct writes have a deterministic HTTP outcome. An inbox failure may
        // surface asynchronously, long after the originating request has succeeded.
        w.expected_failure = match name.as_str() {
            "users.users" | "users.user_roles" | "users.outbox_messages" => "/api/users/register",
            "catalog.categories" => "/api/catalog/categories",
            "catalog.products" | "catalog.outbox_messages" => "/api/catalog/products",
            "inventory.stock_items" | "inventory.stock_movements" => "/restock",
            "inventory.purchase_orders" => "/api/inventory/purchase-orders",
            "inventory.purchase_order_receipts" => "/receive",
            "orders.orders" | "orders.order_items" | "orders.outbox_messages" => "/api/orders",
            "shipments.shipments" | "shipments.outbox_messages" => "/start-picking",
            _ => "",
        };
        if w.expected_failure == "/start-picking" {
            w.step.clone_from(&step);
            w.call(Method::POST, &picking, &w.warehouse.clone(), None)
                .await;
        }
        w.run(&step).await;
        assert!(
            w.expected_failure.is_empty(),
            "[{step}] missed the direct fault probe"
        );
        exec(&pool, &repair).await;
    }

    // With the database healthy again, the same workload succeeds end to end.
    w.strict = true;
    w.run("healthy database").await;
    app.shutdown().await;
    server.abort();
    app.pool.close().await;
}

async fn exec(pool: &sqlx::PgPool, sql: &str) {
    sqlx::query(sqlx::AssertSqlSafe(sql))
        .execute(pool)
        .await
        .unwrap_or_else(|e| panic!("{sql}: {e}"));
}

fn short() -> String {
    Uuid::now_v7().simple().to_string()[22..].to_string()
}

struct FaultWorkload<'a> {
    app: &'a ModularMonolithApp,
    client: Client,
    base: String,
    admin: String,
    catalog: String,
    warehouse: String,
    buyer: String,
    category_id: String,
    product_id: String,
    strict: bool,
    step: String,
    expected_failure: &'static str,
    idempotency_key: Option<String>,
}

impl<'a> FaultWorkload<'a> {
    async fn new(app: &'a ModularMonolithApp, base: String) -> Self {
        let client = Client::new();
        let admin = super::login(&client, &base, "admin@example.com", "Demo!Admin123").await;
        let catalog = super::login(&client, &base, "catalog@example.com", "Demo!Catalog123").await;
        let warehouse =
            super::login(&client, &base, "warehouse@example.com", "Demo!Warehouse123").await;
        let buyer = super::login(&client, &base, "buyer@example.com", "Demo!Buyer123").await;
        let mut w = Self {
            app,
            client,
            base,
            admin: admin.0,
            catalog: catalog.0,
            warehouse: warehouse.0,
            buyer: buyer.0,
            category_id: String::new(),
            product_id: String::new(),
            strict: true,
            step: "setup".into(),
            expected_failure: "",
            idempotency_key: None,
        };
        w.flush().await;
        let token = w.catalog.clone();
        let category = w
            .call(
                Method::POST,
                "/api/catalog/categories",
                &token,
                Some(json!({"slug": format!("fault-{}", short()), "name": "Fault injection"})),
            )
            .await;
        w.category_id = field(&category, "categoryId");
        w.product_id = w.create_product(100_000).await;
        // Provision its stock now: once faults start, the ProductPublished delivery could be dead-lettered.
        w.flush().await;
        let token = w.warehouse.clone();
        let path = format!("/api/inventory/stock/{}", w.product_id);
        w.call(Method::GET, &path, &token, None).await;
        w.strict = false;
        w
    }

    /// Sends one request. A healthy database must answer below 400; a broken one may answer 500, but only
    /// with the generic ProblemDetails.
    async fn call(
        &mut self,
        method: Method,
        path: &str,
        token: &str,
        body: Option<Value>,
    ) -> Value {
        let mut request = self
            .client
            .request(method.clone(), format!("{}{path}", self.base));
        if !token.is_empty() {
            request = request.bearer_auth(token);
        }
        if let Some(key) = &self.idempotency_key {
            request = request.header("Idempotency-Key", key);
        }
        if let Some(body) = body {
            request = request.json(&body);
        }
        let response = request.send().await.unwrap_or_else(|e| {
            panic!("[{}] {method} {path} failed: {e}", self.step);
        });
        let status = response.status();
        let content_type = response
            .headers()
            .get("content-type")
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default()
            .to_string();
        let text = response.text().await.unwrap_or_default();
        // These lists are the operators' view of failures, so they show the messages by design.
        let operator_view = path.starts_with("/api/system/event-bus/dead-letters")
            || path == "/api/system/outbox/failed";
        if !operator_view
            && (text.contains(INJECTED_FAULT)
                || text.contains("_unavailable")
                || text.contains("SQLSTATE"))
        {
            panic!(
                "[{}] {method} {path} leaked the database error: {text}",
                self.step
            );
        }
        if method == Method::POST
            && !self.expected_failure.is_empty()
            && path.ends_with(self.expected_failure)
        {
            assert_eq!(
                status,
                StatusCode::INTERNAL_SERVER_ERROR,
                "[{}] {method} {path} must surface the injected failure: {text}",
                self.step
            );
            self.expected_failure = "";
        }
        if self.strict && status.as_u16() >= 400 {
            panic!(
                "[{}] {method} {path} returned {status} on a healthy database: {text}",
                self.step
            );
        }
        if status == StatusCode::SERVICE_UNAVAILABLE && path == "/ready" {
            // Readiness reports the failed schema checks instead.
        } else if status == StatusCode::INTERNAL_SERVER_ERROR {
            assert!(
                content_type.starts_with("application/problem+json")
                    && text.contains(r#""title":"Server failure""#),
                "[{}] {method} {path} returned a 500 that is not the generic ProblemDetails: {text}",
                self.step
            );
        } else {
            assert!(
                status.as_u16() < 500,
                "[{}] {method} {path} returned {status}: {text}",
                self.step
            );
        }
        serde_json::from_str(&text).unwrap_or(Value::Null)
    }

    /// Publishes a product and, once Inventory has provisioned it, counts in its opening stock.
    async fn create_product(&mut self, stock: i32) -> String {
        let token = self.catalog.clone();
        let body = json!({
            "categoryId": self.category_id, "sku": format!("FLT-{}", short()), "name": "Fault probe",
            "unitPrice": 12.5, "currency": "USD", "weightGrams": 100, "publishImmediately": true,
        });
        let id = field(
            &self
                .call(Method::POST, "/api/catalog/products", &token, Some(body))
                .await,
            "productId",
        );
        if !id.is_empty() {
            self.flush().await;
            let warehouse = self.warehouse.clone();
            self.call(
                Method::PUT,
                &format!("/api/inventory/stock/{id}/adjust"),
                &warehouse,
                Some(json!({"quantityDelta": stock, "reorderThreshold": 1, "reason": "Opening stock"})),
            )
            .await;
        }
        id
    }

    /// Places an order with an Idempotency-Key and retries it, as a client would after a timeout.
    async fn place_order_twice(&mut self, product_id: &str) -> String {
        self.idempotency_key = Some(format!("fault-{}", short()));
        let first = self.place_order(product_id).await;
        let retried = self.place_order(product_id).await;
        self.idempotency_key = None;
        assert!(
            (!self.strict && (first.is_empty() || retried.is_empty())) || retried == first,
            "[{}] a retried order with the same Idempotency-Key created {retried} after {first}",
            self.step
        );
        first
    }

    async fn place_order(&mut self, product_id: &str) -> String {
        let token = self.buyer.clone();
        let body = json!({
            "shippingStreet": "1 Main", "shippingCity": "Austin", "shippingCountry": "USA",
            "shippingPostalCode": "78701", "items": [{"productId": product_id, "quantity": 1}],
        });
        field(
            &self
                .call(Method::POST, "/api/orders", &token, Some(body))
                .await,
            "orderId",
        )
    }

    /// Drains every outbox and the bus a few times; failures stay pending and are retried by later runs.
    async fn flush(&self) {
        for _ in 0..3 {
            for outbox in &self.app.outboxes {
                let result = outbox.process_pending().await;
                if self.strict {
                    result.expect("healthy outbox must drain");
                }
            }
            let idle = self
                .app
                .bus_diagnostics
                .wait_for_idle(Duration::from_secs(3))
                .await;
            assert!(!self.strict || idle, "healthy event bus did not drain");
        }
    }

    async fn run(&mut self, step: &str) {
        self.step = step.to_string();
        let (admin, catalog, warehouse, buyer) = (
            self.admin.clone(),
            self.catalog.clone(),
            self.warehouse.clone(),
            self.buyer.clone(),
        );
        let probe = self.product_id.clone();

        // Users: register, log in, profile and role.
        let registered = self
            .call(
                Method::POST,
                "/api/users/register",
                "",
                Some(json!({
                    "email": format!("fault-{}@example.com", short()), "password": "Fault!Probe123",
                    "firstName": "Fault", "lastName": "Probe",
                })),
            )
            .await;
        let user_id = field(&registered, "userId");
        self.call(
            Method::POST,
            "/api/users/login",
            "",
            Some(json!({"email": "buyer@example.com", "password": "Demo!Buyer123"})),
        )
        .await;
        self.call(
            Method::PUT,
            "/api/users/me/profile",
            &buyer,
            Some(json!({"firstName": "Liam", "lastName": "O'Connor"})),
        )
        .await;
        if !user_id.is_empty() {
            self.call(
                Method::PUT,
                &format!("/api/users/{user_id}/role"),
                &admin,
                Some(json!({"roleName": "WarehouseOperator"})),
            )
            .await;
        }

        // Catalog: a new category and product, then every product change.
        self.call(
            Method::POST,
            "/api/catalog/categories",
            &catalog,
            Some(json!({"slug": format!("fault-{}", short()), "name": "Fault"})),
        )
        .await;
        let product_id = self.create_product(5).await;
        let draft = self
            .call(
                Method::POST,
                "/api/catalog/products",
                &catalog,
                Some(json!({
                    "categoryId": self.category_id, "sku": format!("FLT-{}", short()), "name": "Fault draft",
                    "unitPrice": 3, "currency": "USD", "weightGrams": 10, "publishImmediately": false,
                })),
            )
            .await;
        let draft_id = field(&draft, "productId");
        if !draft_id.is_empty() {
            self.call(
                Method::POST,
                &format!("/api/catalog/products/{draft_id}/publish"),
                &catalog,
                None,
            )
            .await;
        }
        self.call(
            Method::PUT,
            &format!("/api/catalog/products/{probe}"),
            &catalog,
            Some(json!({"name": "Fault probe", "description": "Fault probe", "weightGrams": 100})),
        )
        .await;
        self.call(
            Method::PUT,
            &format!("/api/catalog/products/{probe}/price"),
            &catalog,
            Some(json!({"unitPrice": 12.5})),
        )
        .await;
        self.flush().await;

        // Inventory: restock, adjust and a purchase order lifecycle.
        self.call(
            Method::POST,
            &format!("/api/inventory/stock/{probe}/restock"),
            &warehouse,
            Some(json!({"quantity": 2})),
        )
        .await;
        self.call(
            Method::PUT,
            &format!("/api/inventory/stock/{probe}/adjust"),
            &warehouse,
            Some(json!({"quantityDelta": -1, "reason": "fault"})),
        )
        .await;
        let purchase_order = self
            .call(
                Method::POST,
                "/api/inventory/purchase-orders",
                &warehouse,
                Some(json!({"productId": probe, "supplier": "Fault Supply", "quantity": 4})),
            )
            .await;
        let purchase_order_id = field(&purchase_order, "purchaseOrderId");
        if !purchase_order_id.is_empty() {
            self.call(
                Method::POST,
                &format!("/api/inventory/purchase-orders/{purchase_order_id}/receive"),
                &warehouse,
                Some(json!({"quantity": 2, "receiptReference": format!("ASN-{}", short())})),
            )
            .await;
            self.call(
                Method::POST,
                &format!("/api/inventory/purchase-orders/{purchase_order_id}/cancel"),
                &warehouse,
                None,
            )
            .await;
        }

        // Orders: one order goes all the way to delivery, another is cancelled.
        let shipped_order_id = self.place_order_twice(&probe).await;
        let cancelled_order_id = self.place_order(&probe).await;
        self.flush().await;
        if !cancelled_order_id.is_empty() {
            self.call(
                Method::POST,
                &format!("/api/orders/{cancelled_order_id}/cancel"),
                &buyer,
                None,
            )
            .await;
        }
        let mut shipped = false;
        if !shipped_order_id.is_empty() {
            let shipments = self
                .call(Method::GET, "/api/shipments", &warehouse, None)
                .await;
            let ids: Vec<String> = shipments["items"]
                .as_array()
                .into_iter()
                .flatten()
                .filter(|s| s["orderId"].as_str() == Some(shipped_order_id.as_str()))
                .filter_map(|s| s["id"].as_str().map(str::to_string))
                .collect();
            for id in ids {
                let base = format!("/api/shipments/{id}");
                self.call(
                    Method::POST,
                    &format!("{base}/start-picking"),
                    &warehouse,
                    None,
                )
                .await;
                self.call(Method::POST, &format!("{base}/pack"), &warehouse, None)
                    .await;
                self.call(
                    Method::POST,
                    &format!("{base}/dispatch"),
                    &warehouse,
                    Some(json!({"carrier": "DHL", "trackingCode": "FLT-1"})),
                )
                .await;
                self.call(Method::POST, &format!("{base}/deliver"), &warehouse, None)
                    .await;
                self.call(Method::GET, &base, &warehouse, None).await;
                shipped = true;
            }
        }
        if !product_id.is_empty() {
            self.call(
                Method::POST,
                &format!("/api/catalog/products/{product_id}/discontinue"),
                &catalog,
                None,
            )
            .await;
        }
        self.flush().await;

        // Every read model.
        for path in [
            "/api/users".to_string(),
            "/api/users/me".to_string(),
            "/api/catalog/categories".to_string(),
            "/api/catalog/products?pageSize=5".to_string(),
            format!("/api/catalog/products/{probe}"),
            "/api/inventory/stock".to_string(),
            format!("/api/inventory/stock/{probe}"),
            "/api/inventory/movements?limit=5".to_string(),
            "/api/inventory/purchase-orders".to_string(),
            "/api/orders".to_string(),
            "/api/orders/overview".to_string(),
            "/api/shipments".to_string(),
            "/api/inventory/overview".to_string(),
            "/api/orders?search=a".to_string(),
            "/api/shipments?search=a".to_string(),
            "/api/inventory/stock?search=a".to_string(),
            "/api/inventory/purchase-orders?search=a".to_string(),
            "/api/users?search=a".to_string(),
            "/api/system/event-bus/dead-letters".to_string(),
            "/api/system/outbox/failed".to_string(),
            "/ready".to_string(),
        ] {
            self.call(Method::GET, &path, &admin, None).await;
        }
        if !shipped_order_id.is_empty() {
            self.call(
                Method::GET,
                &format!("/api/orders/{shipped_order_id}"),
                &buyer,
                None,
            )
            .await;
        }

        assert!(
            !self.strict
                || !(user_id.is_empty()
                    || product_id.is_empty()
                    || draft_id.is_empty()
                    || shipped_order_id.is_empty()
                    || cancelled_order_id.is_empty()
                    || purchase_order_id.is_empty()
                    || !shipped),
            "[{step}] the workload did not complete on a healthy database"
        );
    }
}

fn field(body: &Value, name: &str) -> String {
    body[name].as_str().unwrap_or_default().to_string()
}
