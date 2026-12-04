#![recursion_limit = "256"]

use std::collections::HashSet;
use std::env;
use std::sync::Arc;
use std::time::{Duration, Instant};

use axum::extract::{Extension, Request, State};
use axum::http::{header, HeaderName, HeaderValue, Method, StatusCode};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use orbit_catalog_application::{CatalogModuleApi, CreateCategoryCommand, CreateProductCommand};
use orbit_catalog_infrastructure::{build_catalog_module, migrate_catalog_schema};
use orbit_catalog_presentation::catalog_router;
use orbit_catalog_public_api::CatalogPublicApi;
use orbit_common_application::{
    with_trace_parent, CacheService, DateTimeProvider, EventBus, EventBusDiagnostics,
    ExternalIdentityInfo, PermissionService, PermissionsResponse, RecordedSpan, SpanKind,
    SpanSink, W3cTraceContext,
};
use orbit_common_event_bus::{
    ChannelEventBus, EventBusOptions, LazyEventBus, SubscriptionRegistrar,
};
use orbit_common_infrastructure::{
    check_schema_health, create_pg_pool, is_known_insecure_jwt_secret, unix_time_nanos,
    verify_hs512_jwt, verify_zero_public_schema_tables, AuthConfig, InMemoryCacheService,
    OidcJwtVerifier, OtlpHttpExporter, OutboxActivityTracker, RegisteredModuleSchema,
    SystemDateTimeProvider,
};
use orbit_common_presentation::{
    parse_uuid_param, require_permission, AuthOutcome, AuthenticatedPrincipal, RawIdPath,
};
use orbit_inventory_application::InventoryModuleApi;
use orbit_inventory_infrastructure::{migrate_inventory_schema, InventoryModuleBuilder};
use orbit_inventory_presentation::inventory_router;
use orbit_orders_application::OrdersModuleApi;
use orbit_orders_infrastructure::{migrate_orders_schema, OrdersModuleBuilder};
use orbit_orders_presentation::orders_router;
use orbit_shipments_application::ShipmentsModuleApi;
use orbit_shipments_infrastructure::{migrate_shipments_schema, ShipmentsModuleBuilder};
use orbit_shipments_presentation::shipments_router;
use orbit_users_application::{RegisterUserCommand, UsersModuleApi};
use orbit_users_infrastructure::{build_users_module, migrate_users_schema};
use orbit_users_presentation::users_router;
use rust_decimal::Decimal;
use serde::Serialize;
use sqlx::PgPool;
use tokio::task::JoinHandle;
use tower_http::cors::{Any, CorsLayer};

const PERM_SYSTEM_READ: &str = "system:read";

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DemoPersonaDescriptor {
    pub label: &'static str,
    pub role: &'static str,
    pub email: &'static str,
    pub password: &'static str,
    pub first_name: &'static str,
    pub last_name: &'static str,
    pub summary: &'static str,
}

pub const DEMO_PERSONAS: &[DemoPersonaDescriptor] = &[
    DemoPersonaDescriptor {
        label: "Platform Admin",
        role: "Admin",
        email: "admin@orbit.io",
        password: "Orbit!Admin123",
        first_name: "Elena",
        last_name: "Vance",
        summary: "Full access across Users, Catalog, Inventory, Orders, Shipments, and System telemetry.",
    },
    DemoPersonaDescriptor {
        label: "Catalog Manager",
        role: "CatalogManager",
        email: "catalog@orbit.io",
        password: "Orbit!Catalog123",
        first_name: "Marcus",
        last_name: "Chen",
        summary: "Manages categories, SKUs, pricing, and product lifecycle transitions.",
    },
    DemoPersonaDescriptor {
        label: "Warehouse Operator",
        role: "WarehouseOperator",
        email: "warehouse@orbit.io",
        password: "Orbit!Warehouse123",
        first_name: "Sora",
        last_name: "Takahashi",
        summary: "Manages warehouse stock, restocks, picking, packing, carrier dispatch, and delivery.",
    },
    DemoPersonaDescriptor {
        label: "B2B Buyer",
        role: "Customer",
        email: "buyer@orbit.io",
        password: "Orbit!Buyer123",
        first_name: "Liam",
        last_name: "O'Connor",
        summary: "Browses active SKUs, submits purchase orders, and tracks or cancels orders.",
    },
];

#[derive(Debug, Clone)]
pub struct AppConfig {
    pub port: u16,
    pub database_url: String,
    pub apply_migrations: bool,
    pub seed_demo_data: bool,
    pub auth_config: AuthConfig,
    pub channel_capacity: usize,
    pub max_delivery_attempts: u32,
    pub initial_retry_delay_ms: u64,
    pub otel_service_name: String,
    pub otlp_endpoint: Option<String>,
    pub expose_demo_personas: bool,
    pub allowed_origins: Vec<String>,
    pub is_development: bool,
}

impl AppConfig {
    pub fn from_env() -> Result<Self, String> {
        Self::from_lookup(|key| env::var(key).ok())
    }

    pub fn from_lookup<F>(lookup: F) -> Result<Self, String>
    where
        F: Fn(&str) -> Option<String>,
    {
        let port = read_port(&lookup);
        let database_url = read_non_empty(&lookup, &["DATABASE_URL", "ConnectionStrings__Database"])
            .unwrap_or_else(|| {
                "Host=localhost;Port=5432;Database=orbit;Username=orbit;Password=orbit_dev_password"
                    .to_string()
            });

        let apply_migrations = read_bool(
            &lookup,
            &[
                "Database__ApplyMigrationsOnStartup",
                "DATABASE_APPLY_MIGRATIONS",
            ],
            true,
        );
        let seed_demo_data =
            read_bool(&lookup, &["Database__SeedDemoData", "DATABASE_SEED_DEMO_DATA"], false);

        let auth_mode = read_non_empty(&lookup, &["Authentication__Mode", "AUTH_MODE"])
            .unwrap_or_else(|| "LocalJwt".into());
        let oidc_authority =
            read_non_empty(&lookup, &["Authentication__Oidc__Authority", "AUTH_OIDC_AUTHORITY"]);
        let oidc_audience =
            read_non_empty(&lookup, &["Authentication__Oidc__Audience", "AUTH_OIDC_AUDIENCE"]);
        let oidc_metadata_address = read_non_empty(
            &lookup,
            &[
                "Authentication__Oidc__MetadataAddress",
                "AUTH_OIDC_METADATA_ADDRESS",
            ],
        );
        let is_dev = read_non_empty(
            &lookup,
            &["ASPNETCORE_ENVIRONMENT", "RUST_ENV", "ORBIT_ENV"],
        )
        .map(|s| s.eq_ignore_ascii_case("Development"))
        .unwrap_or(false);

        let seed_demo_data = seed_demo_data && is_dev && auth_mode.eq_ignore_ascii_case("LocalJwt");
        if auth_mode.eq_ignore_ascii_case("Oidc") && oidc_audience.is_none() {
            return Err("Authentication:Oidc:Audience is required in OIDC mode".into());
        }

        let oidc_require_https_metadata = read_bool(
            &lookup,
            &[
                "Authentication__Oidc__RequireHttpsMetadata",
                "AUTH_OIDC_REQUIRE_HTTPS",
            ],
            true,
        );
        let oidc_auto_provision = read_bool(
            &lookup,
            &[
                "Authentication__Oidc__AutoProvisionUsers",
                "AUTH_OIDC_AUTO_PROVISION_USERS",
            ],
            true,
        );

        let jwt_issuer = read_non_empty(&lookup, &["Jwt__Issuer", "JWT_ISSUER"])
            .unwrap_or_else(|| "orbit-api".into());
        let jwt_audience = read_non_empty(&lookup, &["Jwt__Audience", "JWT_AUDIENCE"])
            .unwrap_or_else(|| "orbit-web".into());
        let jwt_secret_key = read_non_empty(&lookup, &["Jwt__SecretKey", "JWT_SECRET_KEY"])
            .unwrap_or_else(|| {
                if is_dev {
                    "orbit-local-development-jwt-signing-key-do-not-use-in-production-64b!"
                        .to_string()
                } else {
                    String::new()
                }
            });
        let jwt_expiration_minutes =
            read_i64(&lookup, &["Jwt__ExpirationInMinutes", "JWT_EXPIRATION_MINUTES"], 480);

        let auth_config = AuthConfig {
            mode: auth_mode,
            oidc_authority,
            oidc_audience,
            oidc_metadata_address,
            oidc_require_https_metadata,
            oidc_auto_provision_users: oidc_auto_provision,
            jwt_issuer,
            jwt_audience,
            jwt_secret_key,
            jwt_expiration_minutes,
        };

        let channel_capacity = read_usize(&lookup, &["EventBus__ChannelCapacity"], 1024);
        let max_delivery_attempts = read_u32(&lookup, &["EventBus__MaxDeliveryAttempts"], 3);
        let initial_retry_delay_ms = read_u64(&lookup, &["EventBus__InitialRetryDelayMs"], 75);

        let otel_service_name =
            read_non_empty(&lookup, &["OTEL_SERVICE_NAME"]).unwrap_or_else(|| "Orbit.Api".into());
        let otlp_endpoint = read_non_empty(
            &lookup,
            &[
                "OTEL_EXPORTER_OTLP_HTTP_ENDPOINT",
                "OTEL_EXPORTER_OTLP_ENDPOINT",
            ],
        );

        let mut allowed_origins = Vec::new();
        for idx in 0..10 {
            let key = format!("Cors__AllowedOrigins__{idx}");
            if let Some(raw) = read_non_empty(&lookup, &[&key]) {
                allowed_origins.push(raw);
            }
        }

        let expose_demo_personas = seed_demo_data && !auth_config.is_oidc_mode();
        let cfg = Self {
            port,
            database_url,
            apply_migrations,
            seed_demo_data,
            auth_config,
            channel_capacity,
            max_delivery_attempts,
            initial_retry_delay_ms,
            otel_service_name,
            otlp_endpoint,
            expose_demo_personas,
            allowed_origins,
            is_development: is_dev,
        };
        cfg.validate()?;
        Ok(cfg)
    }

    pub fn validate(&self) -> Result<(), String> {
        if !self.auth_config.is_oidc_mode() {
            if self.auth_config.jwt_secret_key.len() < 64 {
                return Err(
                    "Jwt:SecretKey must be at least 64 bytes for HS512 when Authentication:Mode is LocalJwt."
                        .to_string(),
                );
            }
            if !self.is_development
                && is_known_insecure_jwt_secret(&self.auth_config.jwt_secret_key)
            {
                return Err(
                    "Jwt:SecretKey cannot use a development or placeholder secret outside Development."
                        .to_string(),
                );
            }
        }
        if self.auth_config.is_oidc_mode()
            && self
                .auth_config
                .oidc_authority
                .as_deref()
                .unwrap_or("")
                .trim()
                .is_empty()
        {
            return Err(
                "Authentication:Oidc:Authority must be configured when Authentication:Mode is Oidc."
                    .to_string(),
            );
        }
        Ok(())
    }
}

pub struct OrbitApp {
    pub router: Router,
    pub pool: PgPool,
    pub auth_config: AuthConfig,
    pub bus_diagnostics: Arc<dyn EventBusDiagnostics>,
    pub channel_bus: Arc<ChannelEventBus>,
    pub event_bus: Arc<dyn EventBus>,
    pub outbox_tracker: Arc<OutboxActivityTracker>,
    pub users_api: Arc<UsersModuleApi>,
    pub catalog_api: Arc<CatalogModuleApi>,
    pub catalog_public_api: Arc<dyn CatalogPublicApi>,
    pub inventory_api: Arc<InventoryModuleApi>,
    pub orders_api: Arc<OrdersModuleApi>,
    pub shipments_api: Arc<ShipmentsModuleApi>,
    pub permission_service: Arc<dyn PermissionService>,
    pub cache: Arc<dyn CacheService>,
    background_handles: Vec<JoinHandle<()>>,
}

impl OrbitApp {
    pub fn abort_background_tasks(&self) {
        for handle in &self.background_handles {
            handle.abort();
        }
    }
}

impl Drop for OrbitApp {
    fn drop(&mut self) {
        self.abort_background_tasks();
    }
}

#[derive(Clone)]
struct SystemState {
    pool: PgPool,
    auth_config: AuthConfig,
    otlp_endpoint: Option<String>,
    modules: Vec<RegisteredModuleSchema>,
    bus_diagnostics: Arc<dyn EventBusDiagnostics>,
    expose_demo_personas: bool,
}

#[derive(Clone)]
struct MiddlewareState {
    auth_config: AuthConfig,
    oidc_verifier: Option<Arc<OidcJwtVerifier>>,
    cache: Arc<dyn CacheService>,
    permission_service: Arc<dyn PermissionService>,
    span_sink: Option<Arc<dyn SpanSink>>,
}

pub async fn build_app(config: AppConfig) -> Result<OrbitApp, Box<dyn std::error::Error>> {
    config.validate()?;
    let span_sink: Option<Arc<dyn SpanSink>> = config
        .otlp_endpoint
        .as_deref()
        .and_then(|ep| OtlpHttpExporter::start(config.otel_service_name.clone(), ep))
        .map(|exp| exp as Arc<dyn SpanSink>);

    build_app_with_span_sink(config, span_sink).await
}

pub async fn build_app_with_span_sink(
    config: AppConfig,
    span_sink: Option<Arc<dyn SpanSink>>,
) -> Result<OrbitApp, Box<dyn std::error::Error>> {
    config.validate()?;

    tracing::info!("Connecting to PostgreSQL 18...");
    let pool = create_pg_pool(&config.database_url).await?;

    if config.apply_migrations {
        tracing::info!("Applying per-module PostgreSQL schema migrations...");
        migrate_users_schema(&pool).await?;
        migrate_catalog_schema(&pool).await?;
        migrate_inventory_schema(&pool).await?;
        migrate_orders_schema(&pool).await?;
        migrate_shipments_schema(&pool).await?;
        verify_zero_public_schema_tables(&pool).await?;
        tracing::info!("Verified strict schema-per-module isolation: 0 tables in 'public' schema.");
    }

    let clock: Arc<dyn DateTimeProvider> = Arc::new(SystemDateTimeProvider);
    let cache: Arc<dyn CacheService> = Arc::new(InMemoryCacheService::default());
    let outbox_tracker = Arc::new(OutboxActivityTracker::default());
    let lazy_bus = LazyEventBus::new();
    let event_bus_dyn: Arc<dyn EventBus> = lazy_bus.clone();

    let users_runtime = build_users_module(
        pool.clone(),
        config.auth_config.clone(),
        Arc::clone(&cache),
        Arc::clone(&clock),
        Arc::clone(&event_bus_dyn),
        Arc::clone(&outbox_tracker),
        span_sink.clone(),
    );

    let catalog_runtime = build_catalog_module(
        pool.clone(),
        Arc::clone(&clock),
        Arc::clone(&event_bus_dyn),
        Arc::clone(&outbox_tracker),
        span_sink.clone(),
    );

    let inventory_builder = InventoryModuleBuilder::new(
        pool.clone(),
        Arc::clone(&clock),
        Arc::clone(&event_bus_dyn),
        span_sink.clone(),
    );
    let orders_builder = OrdersModuleBuilder::new(
        pool.clone(),
        Arc::clone(&catalog_runtime.public_api),
        Arc::clone(&clock),
        Arc::clone(&event_bus_dyn),
        span_sink.clone(),
    );
    let shipments_builder = ShipmentsModuleBuilder::new(
        pool.clone(),
        Arc::clone(&clock),
        Arc::clone(&event_bus_dyn),
        span_sink.clone(),
    );

    let mut registrar = SubscriptionRegistrar::new(config.channel_capacity);
    inventory_builder.register_subscriptions(&mut registrar);
    orders_builder.register_subscriptions(&mut registrar);
    shipments_builder.register_subscriptions(&mut registrar);

    let channel_bus = ChannelEventBus::from_registrar(
        registrar,
        EventBusOptions {
            channel_capacity: config.channel_capacity,
            max_delivery_attempts: config.max_delivery_attempts,
            initial_retry_delay_ms: config.initial_retry_delay_ms,
        },
        span_sink.clone(),
    );
    lazy_bus.bind(Arc::clone(&channel_bus));
    let mut background_handles = channel_bus.start_consumers();

    let inventory_runtime = inventory_builder.start_outbox(Arc::clone(&outbox_tracker));
    let orders_runtime = orders_builder.start_outbox(Arc::clone(&outbox_tracker));
    let shipments_runtime = shipments_builder.start_outbox(Arc::clone(&outbox_tracker));

    background_handles.push(users_runtime.outbox_handle);
    background_handles.push(catalog_runtime.outbox_handle);
    background_handles.push(inventory_runtime.outbox_handle);
    background_handles.push(orders_runtime.outbox_handle);
    background_handles.push(shipments_runtime.outbox_handle);

    if config.seed_demo_data {
        seed_demo_workspace(
            &users_runtime.api,
            &catalog_runtime.api,
            channel_bus.as_ref(),
            &outbox_tracker,
        )
        .await;
    }

    let mut modules = vec![
        catalog_runtime.schema_descriptor,
        inventory_runtime.schema_descriptor,
        orders_runtime.schema_descriptor,
        shipments_runtime.schema_descriptor,
        users_runtime.schema_descriptor,
    ];
    modules.sort_by(|a, b| a.module_name.cmp(&b.module_name));

    let bus_diagnostics: Arc<dyn EventBusDiagnostics> =
        Arc::clone(&channel_bus) as Arc<dyn EventBusDiagnostics>;

    let sys_state = SystemState {
        pool: pool.clone(),
        auth_config: config.auth_config.clone(),
        otlp_endpoint: config.otlp_endpoint.clone(),
        modules,
        bus_diagnostics: Arc::clone(&bus_diagnostics),
        expose_demo_personas: config.expose_demo_personas,
    };

    let oidc_verifier = if config.auth_config.is_oidc_mode() {
        Some(Arc::new(
            OidcJwtVerifier::new(
                config
                    .auth_config
                    .oidc_authority
                    .clone()
                    .unwrap_or_default(),
                config.auth_config.oidc_audience.clone(),
                config.auth_config.oidc_require_https_metadata,
            )
            .with_metadata_address(config.auth_config.oidc_metadata_address.clone()),
        ))
    } else {
        None
    };

    let mw_state = MiddlewareState {
        auth_config: config.auth_config.clone(),
        oidc_verifier,
        cache: Arc::clone(&cache),
        permission_service: Arc::clone(&users_runtime.permission_service),
        span_sink,
    };

    let cors = build_cors_layer(&config.allowed_origins);

    let router = Router::new()
        .merge(system_router(sys_state))
        .merge(users_router(Arc::clone(&users_runtime.api)))
        .merge(catalog_router(Arc::clone(&catalog_runtime.api)))
        .merge(inventory_router(Arc::clone(&inventory_runtime.api)))
        .merge(orders_router(Arc::clone(&orders_runtime.api)))
        .merge(shipments_router(Arc::clone(&shipments_runtime.api)))
        .layer(middleware::from_fn_with_state(
            mw_state,
            trace_and_auth_middleware,
        ))
        .layer(cors);

    Ok(OrbitApp {
        router,
        pool,
        auth_config: config.auth_config,
        bus_diagnostics,
        channel_bus,
        event_bus: event_bus_dyn,
        outbox_tracker,
        users_api: users_runtime.api,
        catalog_api: catalog_runtime.api,
        catalog_public_api: catalog_runtime.public_api,
        inventory_api: inventory_runtime.api,
        orders_api: orders_runtime.api,
        shipments_api: shipments_runtime.api,
        permission_service: users_runtime.permission_service,
        cache,
        background_handles,
    })
}

fn system_router(state: SystemState) -> Router {
    let mut router = Router::new()
        .route("/health", get(health_endpoint))
        .route("/ready", get(ready_endpoint))
        .route("/openapi/v1.json", get(openapi_endpoint))
        .route("/api/system/architecture", get(architecture_endpoint))
        .route(
            "/api/system/event-bus/dead-letters/{id}/replay",
            post(replay_dead_letter_endpoint),
        );

    if state.expose_demo_personas {
        router = router.route("/api/system/demo-personas", get(demo_personas_endpoint));
    }

    router.with_state(state)
}

async fn health_endpoint() -> Response {
    (
        StatusCode::OK,
        Json(serde_json::json!({
            "status": "Healthy",
            "totalDurationMs": 0.05,
            "checks": []
        })),
    )
        .into_response()
}

async fn ready_endpoint(State(state): State<SystemState>) -> Response {
    let start = Instant::now();
    let schemas = ["users", "catalog", "inventory", "orders", "shipments"];
    let mut checks = Vec::with_capacity(schemas.len());
    let mut all_healthy = true;

    for schema in schemas {
        match check_schema_health(&state.pool, schema).await {
            Ok(duration_ms) => {
                checks.push(serde_json::json!({
                    "name": format!("schema:{schema}"),
                    "status": "Healthy",
                    "durationMs": duration_ms,
                    "error": null
                }));
            }
            Err(err) => {
                all_healthy = false;
                checks.push(serde_json::json!({
                    "name": format!("schema:{schema}"),
                    "status": "Unhealthy",
                    "durationMs": 0.0,
                    "error": err
                }));
            }
        }
    }

    let total_ms = (start.elapsed().as_secs_f64() * 1000.0 * 100.0).round() / 100.0;
    let status_code = if all_healthy {
        StatusCode::OK
    } else {
        StatusCode::SERVICE_UNAVAILABLE
    };
    let status_str = if all_healthy { "Healthy" } else { "Unhealthy" };

    (
        status_code,
        Json(serde_json::json!({
            "status": status_str,
            "totalDurationMs": total_ms,
            "checks": checks
        })),
    )
        .into_response()
}

async fn architecture_endpoint(State(state): State<SystemState>) -> Response {
    let oidc_authority = if state.auth_config.is_oidc_mode() {
        state.auth_config.oidc_authority.clone()
    } else {
        None
    };

    let otlp_enabled = state
        .otlp_endpoint
        .as_deref()
        .map(|s| !s.trim().is_empty())
        .unwrap_or(false);

    let payload = serde_json::json!({
        "service": "Orbit Modular Monolith",
        "runtime": "Rust (Axum + SQLx)",
        "databaseEngine": "PostgreSQL 18 (Schema-per-Module)",
        "messagingTransport": "Tokio Bounded MPSC Topic Pub/Sub + Transactional Outbox/Inbox",
        "authentication": {
            "mode": state.auth_config.mode,
            "authorizationModel": "In-App RBAC",
            "oidcAuthority": oidc_authority
        },
        "openTelemetry": {
            "otlpExporterEnabled": otlp_enabled,
            "otlpEndpoint": state.otlp_endpoint,
            "signals": ["Traces", "Metrics", "Logs"]
        },
        "modules": state.modules,
        "eventBus": state.bus_diagnostics.get_snapshot()
    });

    (StatusCode::OK, Json(payload)).into_response()
}

async fn demo_personas_endpoint() -> Response {
    (StatusCode::OK, Json(DEMO_PERSONAS)).into_response()
}

async fn replay_dead_letter_endpoint(
    State(state): State<SystemState>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_SYSTEM_READ) {
        return resp;
    }
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    if state.bus_diagnostics.replay_dead_letter(id).await {
        StatusCode::NO_CONTENT.into_response()
    } else {
        StatusCode::NOT_FOUND.into_response()
    }
}

async fn openapi_endpoint() -> Response {
    let spec = serde_json::json!({
        "openapi": "3.1.0",
        "info": {
            "title": "Orbit Modular Monolith API (Rust Runtime)",
            "version": "v1",
            "description": "Schema-per-module modular monolith powered by Rust, Axum 0.8, SQLx, and Tokio bounded MPSC pub/sub."
        },
        "paths": {
            "/health": { "get": { "tags": ["System"], "summary": "Liveness probe" } },
            "/ready": { "get": { "tags": ["System"], "summary": "Readiness probe across all 5 PostgreSQL schemas" } },
            "/api/system/architecture": { "get": { "tags": ["System"], "summary": "Runtime, module schemas, and EventBus diagnostics" } },
            "/api/system/demo-personas": { "get": { "tags": ["System"], "summary": "Seeded demo personas" } },
            "/api/system/event-bus/dead-letters/{id}/replay": { "post": { "tags": ["System"], "summary": "Replay dead-lettered integration event" } },
            "/api/users/register": { "post": { "tags": ["Users"], "summary": "Register local user" } },
            "/api/users/login": { "post": { "tags": ["Users"], "summary": "Authenticate and issue HS512 JWT" } },
            "/api/users/me": { "get": { "tags": ["Users"], "summary": "Current user profile" } },
            "/api/users": { "get": { "tags": ["Users"], "summary": "List all users" } },
            "/api/users/me/profile": { "put": { "tags": ["Users"], "summary": "Update current user profile" } },
            "/api/users/{id}/role": { "put": { "tags": ["Users"], "summary": "Change user RBAC role" } },
            "/api/catalog/categories": { "get": { "tags": ["Catalog"] }, "post": { "tags": ["Catalog"] } },
            "/api/catalog/products": { "get": { "tags": ["Catalog"] }, "post": { "tags": ["Catalog"] } },
            "/api/catalog/products/{id}": { "get": { "tags": ["Catalog"] }, "put": { "tags": ["Catalog"] } },
            "/api/catalog/products/{id}/publish": { "post": { "tags": ["Catalog"] } },
            "/api/catalog/products/{id}/price": { "put": { "tags": ["Catalog"] } },
            "/api/catalog/products/{id}/discontinue": { "post": { "tags": ["Catalog"] } },
            "/api/inventory/stock": { "get": { "tags": ["Inventory"] } },
            "/api/inventory/stock/{productId}": { "get": { "tags": ["Inventory"] } },
            "/api/inventory/stock/{productId}/restock": { "post": { "tags": ["Inventory"] } },
            "/api/inventory/stock/{productId}/adjust": { "put": { "tags": ["Inventory"] } },
            "/api/inventory/purchase-orders": { "get": { "tags": ["Inventory"] }, "post": { "tags": ["Inventory"] } },
            "/api/inventory/purchase-orders/{id}/receive": { "post": { "tags": ["Inventory"] } },
            "/api/inventory/purchase-orders/{id}/cancel": { "post": { "tags": ["Inventory"] } },
            "/api/inventory/movements": { "get": { "tags": ["Inventory"] } },
            "/api/orders": { "get": { "tags": ["Orders"] }, "post": { "tags": ["Orders"] } },
            "/api/orders/overview": { "get": { "tags": ["Orders"] } },
            "/api/orders/{id}": { "get": { "tags": ["Orders"] } },
            "/api/orders/{id}/cancel": { "post": { "tags": ["Orders"] } },
            "/api/shipments": { "get": { "tags": ["Shipments"] } },
            "/api/shipments/{id}": { "get": { "tags": ["Shipments"] } },
            "/api/shipments/{id}/start-picking": { "post": { "tags": ["Shipments"] } },
            "/api/shipments/{id}/pack": { "post": { "tags": ["Shipments"] } },
            "/api/shipments/{id}/dispatch": { "post": { "tags": ["Shipments"] } },
            "/api/shipments/{id}/deliver": { "post": { "tags": ["Shipments"] } }
        }
    });
    (StatusCode::OK, Json(spec)).into_response()
}

async fn trace_and_auth_middleware(
    State(state): State<MiddlewareState>,
    mut req: Request,
    next: Next,
) -> Response {
    let method = req.method().as_str().to_string();
    let path = req.uri().path().to_string();

    let incoming_tp = req
        .headers()
        .get("traceparent")
        .and_then(|v| v.to_str().ok())
        .and_then(W3cTraceContext::parse_traceparent);

    let (span_ctx, parent_span_id) = match incoming_tp {
        Some(parent) => {
            let (child, p_id) = parent.child_span();
            (child, Some(p_id))
        }
        None => (W3cTraceContext::generate_root(), None),
    };
    let active_tp = span_ctx.to_traceparent();

    let auth_outcome = resolve_auth_outcome(&state, req.headers()).await;
    req.extensions_mut().insert(auth_outcome);

    let start_ns = unix_time_nanos();
    let mut response = with_trace_parent(Some(active_tp.clone()), next.run(req)).await;
    let end_ns = unix_time_nanos();

    if let Ok(hv) = HeaderValue::from_str(&active_tp) {
        response
            .headers_mut()
            .insert(HeaderName::from_static("traceparent"), hv);
    }

    if let Some(sink) = &state.span_sink {
        let status = response.status().as_u16();
        let status_error = if status >= 500 {
            Some(format!("HTTP {status}"))
        } else {
            None
        };
        sink.record_span(RecordedSpan {
            trace_id: span_ctx.trace_id,
            span_id: span_ctx.span_id,
            parent_span_id,
            name: format!("{method} {path}"),
            kind: SpanKind::Server,
            start_time_unix_nano: start_ns,
            end_time_unix_nano: end_ns,
            status_error,
            attributes: vec![
                ("http.request.method".into(), method),
                ("url.path".into(), path),
                ("http.response.status_code".into(), status.to_string()),
            ],
        });
    }

    response
}

async fn resolve_auth_outcome(
    state: &MiddlewareState,
    headers: &axum::http::HeaderMap,
) -> AuthOutcome {
    let Some(raw_auth) = headers
        .get(header::AUTHORIZATION)
        .and_then(|h| h.to_str().ok())
    else {
        return AuthOutcome::Anonymous;
    };

    let trimmed = raw_auth.trim();
    let Some(token) = trimmed
        .strip_prefix("Bearer ")
        .or_else(|| trimmed.strip_prefix("bearer "))
        .map(str::trim)
        .filter(|t| !t.is_empty())
    else {
        return AuthOutcome::InvalidToken;
    };

    if !state.auth_config.is_oidc_mode() {
        let Ok(claims) = verify_hs512_jwt(&state.auth_config, token) else {
            return AuthOutcome::InvalidToken;
        };

        let identity_id = claims
            .nameid
            .clone()
            .unwrap_or_else(|| claims.sub.clone());

        let Some(perms_resp) = get_cached_or_load_permissions(state, &identity_id, None).await
        else {
            return AuthOutcome::InvalidToken;
        };

        let permissions: HashSet<String> = perms_resp.permissions.into_iter().collect();
        return AuthOutcome::Authenticated(AuthenticatedPrincipal {
            user_id: perms_resp.user_id,
            identity_id,
            email: claims.email,
            permissions,
        });
    }

    let Some(verifier) = &state.oidc_verifier else {
        return AuthOutcome::InvalidToken;
    };
    let Ok(claims) = verifier.verify_token(token).await else {
        return AuthOutcome::InvalidToken;
    };
    let identity_id = orbit_common_infrastructure::external_identity_key(&claims.iss, &claims.sub);
    let email = claims
        .email
        .clone()
        .unwrap_or_else(|| format!("{}@external.idp.local", identity_id.trim_start_matches("oidc:")));
    let first_name = claims
        .given_name
        .clone()
        .unwrap_or_else(|| email.split('@').next().unwrap_or("External").to_string());
    let last_name = claims
        .family_name
        .clone()
        .unwrap_or_else(|| "User".to_string());

    let ext = if state.auth_config.oidc_auto_provision_users {
        Some(ExternalIdentityInfo {
            identity_id: identity_id.clone(),
            email: email.clone(),
            first_name,
            last_name,
        })
    } else {
        None
    };

    let Some(perms_resp) = get_cached_or_load_permissions(state, &identity_id, ext).await else {
        return AuthOutcome::InvalidToken;
    };
    let permissions: HashSet<String> = perms_resp.permissions.into_iter().collect();
    AuthOutcome::Authenticated(AuthenticatedPrincipal {
        user_id: perms_resp.user_id,
        identity_id,
        email: Some(email),
        permissions,
    })
}

async fn get_cached_or_load_permissions(
    state: &MiddlewareState,
    identity_id: &str,
    external_info: Option<ExternalIdentityInfo>,
) -> Option<PermissionsResponse> {
    let cache_key = format!("auth:permissions:{identity_id}");
    if let Some(cached_val) = state.cache.get_json(&cache_key).await {
        if let Ok(parsed) = serde_json::from_value::<PermissionsResponse>(cached_val) {
            return Some(parsed);
        }
    }

    let loaded = match external_info {
        Some(ext) => {
            state
                .permission_service
                .get_or_provision_external_user(ext)
                .await
        }
        None => {
            state
                .permission_service
                .get_user_permissions(identity_id)
                .await
        }
    }
    .ok()?;

    if let Ok(json_val) = serde_json::to_value(&loaded) {
        state
            .cache
            .set_json(&cache_key, json_val, Duration::from_secs(300))
            .await;
    }
    Some(loaded)
}

async fn seed_demo_workspace(
    users_api: &UsersModuleApi,
    catalog_api: &CatalogModuleApi,
    bus_diagnostics: &dyn EventBusDiagnostics,
    outbox_tracker: &OutboxActivityTracker,
) {
    for persona in DEMO_PERSONAS {
        let _ = users_api
            .register_user(RegisterUserCommand {
                email: persona.email.to_string(),
                password: persona.password.to_string(),
                first_name: persona.first_name.to_string(),
                last_name: persona.last_name.to_string(),
                role_name: Some(persona.role.to_string()),
            })
            .await;
    }

    if let Ok(existing) = catalog_api.get_categories().await {
        if !existing.is_empty() {
            wait_for_seed_drain(bus_diagnostics, outbox_tracker).await;
            return;
        }
    }

    tracing::info!("Seeding initial Orbit B2B catalog and warehouse stock...");

    let compute_cat = catalog_api
        .create_category(CreateCategoryCommand {
            slug: "compute-nodes".into(),
            name: "Compute & Rack Nodes".into(),
            description: "High-density rack servers and AI inference blade units.".into(),
        })
        .await;

    let network_cat = catalog_api
        .create_category(CreateCategoryCommand {
            slug: "optical-networking".into(),
            name: "Optical Networking".into(),
            description: "Top-of-rack switches, transceivers, and low-latency interconnects."
                .into(),
        })
        .await;

    let edge_cat = catalog_api
        .create_category(CreateCategoryCommand {
            slug: "industrial-edge".into(),
            name: "Industrial Edge Gateways".into(),
            description: "Ruggedized telemetry gateways and DIN-rail sensor controllers.".into(),
        })
        .await;

    if let Ok(cat_id) = compute_cat {
        let _ = catalog_api
            .create_product(CreateProductCommand {
                category_id: cat_id,
                sku: "SRV-BLADE-X2".into(),
                name: "Orbit Blade Server X2 (64-Core)".into(),
                description: "Dual-socket 2U rackmount compute node with redundant NVMe bays."
                    .into(),
                unit_price: Decimal::new(425000, 2),
                currency: "USD".into(),
                weight_grams: 14800,
                initial_stock_quantity: 18,
                reorder_threshold: 5,
                publish_immediately: true,
            })
            .await;

        let _ = catalog_api
            .create_product(CreateProductCommand {
                category_id: cat_id,
                sku: "GPU-MOD-H200".into(),
                name: "Tensor Accelerator Module 141GB".into(),
                description:
                    "High-bandwidth PCIe Gen5 inference accelerator card — scarce allocation."
                        .into(),
                unit_price: Decimal::new(890000, 2),
                currency: "USD".into(),
                weight_grams: 3200,
                initial_stock_quantity: 2,
                reorder_threshold: 3,
                publish_immediately: true,
            })
            .await;
    }

    if let Ok(cat_id) = network_cat {
        let _ = catalog_api
            .create_product(CreateProductCommand {
                category_id: cat_id,
                sku: "SW-TOR-400G".into(),
                name: "32-Port 400GbE Top-of-Rack Switch".into(),
                description: "Non-blocking L2/L3 spine-leaf optical switch with redundant PSUs."
                    .into(),
                unit_price: Decimal::new(610000, 2),
                currency: "USD".into(),
                weight_grams: 9400,
                initial_stock_quantity: 12,
                reorder_threshold: 4,
                publish_immediately: true,
            })
            .await;

        let _ = catalog_api
            .create_product(CreateProductCommand {
                category_id: cat_id,
                sku: "OPT-QSFP-DD".into(),
                name: "400G QSFP-DD Optical Transceiver".into(),
                description: "Single-mode 2km optical transceiver module for data center fabrics."
                    .into(),
                unit_price: Decimal::new(39000, 2),
                currency: "USD".into(),
                weight_grams: 180,
                initial_stock_quantity: 60,
                reorder_threshold: 15,
                publish_immediately: true,
            })
            .await;
    }

    if let Ok(cat_id) = edge_cat {
        let _ = catalog_api
            .create_product(CreateProductCommand {
                category_id: cat_id,
                sku: "EDG-GW-PRO".into(),
                name: "Rugged Industrial Telemetry Gateway".into(),
                description:
                    "IP67 fanless edge controller with dual LTE/5G uplink and Modbus/OPC-UA.".into(),
                unit_price: Decimal::new(115000, 2),
                currency: "USD".into(),
                weight_grams: 2100,
                initial_stock_quantity: 24,
                reorder_threshold: 6,
                publish_immediately: true,
            })
            .await;

        let _ = catalog_api
            .create_product(CreateProductCommand {
                category_id: cat_id,
                sku: "EDG-NPU-MINI".into(),
                name: "Compact Vision Edge Unit (Draft)".into(),
                description:
                    "Next-generation DIN-rail optical inspection unit awaiting final QA sign-off."
                        .into(),
                unit_price: Decimal::new(78000, 2),
                currency: "USD".into(),
                weight_grams: 950,
                initial_stock_quantity: 15,
                reorder_threshold: 5,
                publish_immediately: false,
            })
            .await;
    }

    wait_for_seed_drain(bus_diagnostics, outbox_tracker).await;
}

async fn wait_for_seed_drain(
    bus_diagnostics: &dyn EventBusDiagnostics,
    outbox_tracker: &OutboxActivityTracker,
) {
    let start = Instant::now();
    tokio::time::sleep(Duration::from_millis(80)).await;
    while start.elapsed() < Duration::from_secs(5) {
        if !outbox_tracker.is_busy()
            && bus_diagnostics
                .wait_for_idle(Duration::from_millis(200))
                .await
        {
            break;
        }
        tokio::time::sleep(Duration::from_millis(40)).await;
    }
}

fn build_cors_layer(configured_origins: &[String]) -> CorsLayer {
    let mut origins: Vec<HeaderValue> = Vec::new();
    for raw in configured_origins {
        if let Ok(hv) = HeaderValue::from_str(raw) {
            origins.push(hv);
        }
    }
    if origins.is_empty() {
        for default_origin in [
            "http://localhost:3000",
            "http://127.0.0.1:3000",
            "http://localhost:5173",
            "http://127.0.0.1:5173",
        ] {
            if let Ok(hv) = HeaderValue::from_str(default_origin) {
                origins.push(hv);
            }
        }
    }

    CorsLayer::new()
        .allow_origin(origins)
        .allow_headers(Any)
        .allow_methods([
            Method::GET,
            Method::POST,
            Method::PUT,
            Method::DELETE,
            Method::OPTIONS,
        ])
}

fn read_non_empty<F>(lookup: &F, keys: &[&str]) -> Option<String>
where
    F: Fn(&str) -> Option<String>,
{
    for &k in keys {
        if let Some(val) = lookup(k) {
            let trimmed = val.trim();
            if !trimmed.is_empty() {
                return Some(trimmed.to_string());
            }
        }
    }
    None
}

fn read_port<F>(lookup: &F) -> u16
where
    F: Fn(&str) -> Option<String>,
{
    if let Some(raw) = read_non_empty(lookup, &["PORT", "ASPNETCORE_HTTP_PORTS"]) {
        let first = raw.split([';', ',']).next().unwrap_or("8080").trim();
        if let Ok(port) = first.parse::<u16>() {
            return port;
        }
    }
    8080
}

fn read_bool<F>(lookup: &F, keys: &[&str], default_val: bool) -> bool
where
    F: Fn(&str) -> Option<String>,
{
    let Some(raw) = read_non_empty(lookup, keys) else {
        return default_val;
    };
    match raw.to_ascii_lowercase().as_str() {
        "true" | "1" | "yes" => true,
        "false" | "0" | "no" => false,
        _ => default_val,
    }
}

fn read_i64<F>(lookup: &F, keys: &[&str], default_val: i64) -> i64
where
    F: Fn(&str) -> Option<String>,
{
    read_non_empty(lookup, keys)
        .and_then(|s| s.parse::<i64>().ok())
        .unwrap_or(default_val)
}

fn read_usize<F>(lookup: &F, keys: &[&str], default_val: usize) -> usize
where
    F: Fn(&str) -> Option<String>,
{
    read_non_empty(lookup, keys)
        .and_then(|s| s.parse::<usize>().ok())
        .unwrap_or(default_val)
}

fn read_u32<F>(lookup: &F, keys: &[&str], default_val: u32) -> u32
where
    F: Fn(&str) -> Option<String>,
{
    read_non_empty(lookup, keys)
        .and_then(|s| s.parse::<u32>().ok())
        .unwrap_or(default_val)
}

fn read_u64<F>(lookup: &F, keys: &[&str], default_val: u64) -> u64
where
    F: Fn(&str) -> Option<String>,
{
    read_non_empty(lookup, keys)
        .and_then(|s| s.parse::<u64>().ok())
        .unwrap_or(default_val)
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use super::*;

    fn map_lookup(entries: &[(&str, &str)]) -> impl Fn(&str) -> Option<String> {
        let map: HashMap<String, String> = entries
            .iter()
            .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
            .collect();
        move |k: &str| map.get(k).cloned()
    }

    #[test]
    fn app_config_defaults_and_custom_overrides_parse_cleanly() {
        // Outside Development, missing JWT_SECRET_KEY must fail fast
        assert!(AppConfig::from_lookup(map_lookup(&[])).is_err());
        assert!(AppConfig::from_lookup(map_lookup(&[(
            "JWT_SECRET_KEY",
            "orbit-local-development-jwt-signing-key-do-not-use-in-production-64b!"
        )]))
        .is_err());

        let default_cfg = AppConfig::from_lookup(map_lookup(&[("ASPNETCORE_ENVIRONMENT", "Development")]))
            .expect("development default config valid");
        assert_eq!(default_cfg.port, 8080);
        assert!(default_cfg.apply_migrations);
        assert!(!default_cfg.seed_demo_data);
        assert!(!default_cfg.expose_demo_personas);
        assert_eq!(default_cfg.auth_config.mode, "LocalJwt");
        assert_eq!(default_cfg.channel_capacity, 1024);
        assert_eq!(default_cfg.max_delivery_attempts, 3);
        assert_eq!(default_cfg.initial_retry_delay_ms, 75);

        let custom_cfg = AppConfig::from_lookup(map_lookup(&[
            ("ASPNETCORE_HTTP_PORTS", "9090;9091"),
            ("DATABASE_URL", "postgres://u:p@localhost:5432/db"),
            ("DATABASE_APPLY_MIGRATIONS", "false"),
            ("DATABASE_SEED_DEMO_DATA", "0"),
            ("RUST_ENV", "Development"),
            ("JWT_ISSUER", "custom-iss"),
            ("JWT_AUDIENCE", "custom-aud"),
            ("JWT_EXPIRATION_MINUTES", "120"),
            ("EventBus__ChannelCapacity", "256"),
            ("EventBus__MaxDeliveryAttempts", "5"),
            ("EventBus__InitialRetryDelayMs", "25"),
            ("OTEL_SERVICE_NAME", "Orbit.Test"),
            ("OTEL_EXPORTER_OTLP_ENDPOINT", "http://127.0.0.1:4318"),
            ("Cors__AllowedOrigins__0", "https://console.orbit.io"),
        ]))
        .expect("custom config valid");

        assert_eq!(custom_cfg.port, 9090);
        assert!(!custom_cfg.apply_migrations);
        assert!(!custom_cfg.seed_demo_data);
        assert!(!custom_cfg.expose_demo_personas);
        assert_eq!(custom_cfg.auth_config.jwt_issuer, "custom-iss");
        assert_eq!(custom_cfg.auth_config.jwt_expiration_minutes, 120);
        assert_eq!(custom_cfg.channel_capacity, 256);
        assert_eq!(custom_cfg.max_delivery_attempts, 5);
        assert_eq!(custom_cfg.initial_retry_delay_ms, 25);
        assert_eq!(custom_cfg.allowed_origins, vec!["https://console.orbit.io"]);

        // Ensure CORS layer constructs with custom and default origins
        let _ = build_cors_layer(&custom_cfg.allowed_origins);
        let _ = build_cors_layer(&[]);
    }

    #[test]
    fn app_config_validates_jwt_secret_length_and_oidc_authority() {
        let short_secret = AppConfig::from_lookup(map_lookup(&[
            ("JWT_SECRET_KEY", "too-short"),
            ("DATABASE_APPLY_MIGRATIONS", "yes"),
            ("DATABASE_SEED_DEMO_DATA", "no"),
            ("PORT", "not-a-number"),
        ]));
        assert!(short_secret.is_err());

        let missing_oidc_auth = AppConfig::from_lookup(map_lookup(&[("AUTH_MODE", "Oidc")]));
        assert!(missing_oidc_auth.is_err());

        let valid_oidc = AppConfig::from_lookup(map_lookup(&[
            ("AUTH_MODE", "Oidc"),
            ("AUTH_OIDC_AUTHORITY", "https://idp.orbit.io"),
            ("AUTH_OIDC_AUDIENCE", "orbit-api"),
            ("Authentication__Oidc__AutoProvisionUsers", "maybe"),
        ]))
        .expect("valid OIDC config");
        assert!(valid_oidc.auth_config.is_oidc_mode());
        assert!(valid_oidc.auth_config.oidc_auto_provision_users);
        assert!(valid_oidc.auth_config.oidc_require_https_metadata);
    }

    #[test]
    fn app_config_from_env_uses_valid_defaults_in_development() {
        let cfg = AppConfig::from_lookup(map_lookup(&[("ORBIT_ENV", "Development")]))
            .expect("env config valid");
        assert!(cfg.port > 0);
    }
}
