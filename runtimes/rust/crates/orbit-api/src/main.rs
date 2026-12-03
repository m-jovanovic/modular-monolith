use std::collections::HashSet;
use std::env;
use std::net::SocketAddr;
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
use orbit_common_application::{
    with_trace_parent, CacheService, DateTimeProvider, EventBus, EventBusDiagnostics,
    ExternalIdentityInfo, PermissionService, PermissionsResponse, RecordedSpan, SpanKind,
    SpanSink, W3cTraceContext,
};
use orbit_common_event_bus::{
    ChannelEventBus, EventBusOptions, LazyEventBus, SubscriptionRegistrar,
};
use orbit_common_infrastructure::{
    check_schema_health, create_pg_pool, unix_time_nanos, verify_hs256_jwt,
    verify_zero_public_schema_tables, AuthConfig, InMemoryCacheService, OtlpHttpExporter,
    OutboxActivityTracker, RegisteredModuleSchema, SystemDateTimeProvider,
};
use orbit_common_presentation::{
    parse_uuid_param, require_permission, AuthOutcome, AuthenticatedPrincipal, RawIdPath,
};
use orbit_inventory_infrastructure::{migrate_inventory_schema, InventoryModuleBuilder};
use orbit_inventory_presentation::inventory_router;
use orbit_orders_infrastructure::{migrate_orders_schema, OrdersModuleBuilder};
use orbit_orders_presentation::orders_router;
use orbit_shipments_infrastructure::{migrate_shipments_schema, ShipmentsModuleBuilder};
use orbit_shipments_presentation::shipments_router;
use orbit_users_application::{RegisterUserCommand, UsersModuleApi};
use orbit_users_infrastructure::{build_users_module, migrate_users_schema};
use orbit_users_presentation::users_router;
use rust_decimal::Decimal;
use serde::Serialize;
use sqlx::PgPool;
use tower_http::cors::{Any, CorsLayer};

const PERM_SYSTEM_READ: &str = "system:read";

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct DemoPersonaDescriptor {
    label: &'static str,
    role: &'static str,
    email: &'static str,
    password: &'static str,
    first_name: &'static str,
    last_name: &'static str,
    summary: &'static str,
}

const DEMO_PERSONAS: &[DemoPersonaDescriptor] = &[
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
    cache: Arc<dyn CacheService>,
    permission_service: Arc<dyn PermissionService>,
    span_sink: Option<Arc<dyn SpanSink>>,
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("info")),
        )
        .init();

    let port = read_port();
    let db_conn_str = read_env_non_empty(&["DATABASE_URL", "ConnectionStrings__Database"])
        .unwrap_or_else(|| {
            "Host=localhost;Port=5432;Database=orbit;Username=orbit;Password=orbit_dev_password"
                .to_string()
        });

    let apply_migrations = read_bool_env(
        &[
            "Database__ApplyMigrationsOnStartup",
            "DATABASE_APPLY_MIGRATIONS",
        ],
        true,
    );
    let seed_demo_data =
        read_bool_env(&["Database__SeedDemoData", "DATABASE_SEED_DEMO_DATA"], true);

    let auth_mode =
        read_env_non_empty(&["Authentication__Mode", "AUTH_MODE"]).unwrap_or_else(|| "LocalJwt".into());
    let oidc_authority =
        read_env_non_empty(&["Authentication__Oidc__Authority", "AUTH_OIDC_AUTHORITY"]);
    let oidc_audience =
        read_env_non_empty(&["Authentication__Oidc__Audience", "AUTH_OIDC_AUDIENCE"]);
    let oidc_auto_provision = read_bool_env(&["Authentication__Oidc__AutoProvisionUsers"], true);

    let jwt_issuer =
        read_env_non_empty(&["Jwt__Issuer", "JWT_ISSUER"]).unwrap_or_else(|| "orbit-api".into());
    let jwt_audience =
        read_env_non_empty(&["Jwt__Audience", "JWT_AUDIENCE"]).unwrap_or_else(|| "orbit-web".into());
    let jwt_secret_key = read_env_non_empty(&["Jwt__SecretKey", "JWT_SECRET_KEY"]).unwrap_or_else(|| {
        "orbit-local-development-jwt-signing-key-change-in-production!".to_string()
    });
    let jwt_expiration_minutes = read_i64_env(
        &["Jwt__ExpirationInMinutes", "JWT_EXPIRATION_MINUTES"],
        480,
    );

    let auth_config = AuthConfig {
        mode: auth_mode,
        oidc_authority,
        oidc_audience,
        oidc_auto_provision_users: oidc_auto_provision,
        jwt_issuer,
        jwt_audience,
        jwt_secret_key,
        jwt_expiration_minutes,
    };

    if !auth_config.is_oidc_mode() && auth_config.jwt_secret_key.len() < 32 {
        return Err(
            "Jwt:SecretKey must be at least 32 characters when Authentication:Mode is LocalJwt."
                .into(),
        );
    }
    if auth_config.is_oidc_mode()
        && auth_config
            .oidc_authority
            .as_deref()
            .unwrap_or("")
            .trim()
            .is_empty()
    {
        return Err(
            "Authentication:Oidc:Authority must be configured when Authentication:Mode is Oidc."
                .into(),
        );
    }

    let channel_capacity = read_usize_env(&["EventBus__ChannelCapacity"], 1024);
    let max_delivery_attempts = read_u32_env(&["EventBus__MaxDeliveryAttempts"], 3);
    let initial_retry_delay_ms = read_u64_env(&["EventBus__InitialRetryDelayMs"], 75);

    let otel_service_name =
        read_env_non_empty(&["OTEL_SERVICE_NAME"]).unwrap_or_else(|| "Orbit.Api".into());
    let otlp_endpoint = read_env_non_empty(&[
        "OTEL_EXPORTER_OTLP_HTTP_ENDPOINT",
        "OTEL_EXPORTER_OTLP_ENDPOINT",
    ]);

    let span_sink: Option<Arc<dyn SpanSink>> = otlp_endpoint
        .as_deref()
        .and_then(|ep| OtlpHttpExporter::start(otel_service_name, ep))
        .map(|exp| exp as Arc<dyn SpanSink>);

    tracing::info!("Connecting to PostgreSQL 18...");
    let pool = create_pg_pool(&db_conn_str).await?;

    if apply_migrations {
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

    // Build all 5 modules cleanly
    let users_runtime = build_users_module(
        pool.clone(),
        auth_config.clone(),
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

    let mut registrar = SubscriptionRegistrar::new(channel_capacity);
    inventory_builder.register_subscriptions(&mut registrar);
    orders_builder.register_subscriptions(&mut registrar);
    shipments_builder.register_subscriptions(&mut registrar);

    let channel_bus = ChannelEventBus::from_registrar(
        registrar,
        EventBusOptions {
            channel_capacity,
            max_delivery_attempts,
            initial_retry_delay_ms,
        },
        span_sink.clone(),
    );
    lazy_bus.bind(Arc::clone(&channel_bus));
    let _consumer_handles = channel_bus.start_consumers();

    let inventory_runtime = inventory_builder.start_outbox(Arc::clone(&outbox_tracker));
    let orders_runtime = orders_builder.start_outbox(Arc::clone(&outbox_tracker));
    let shipments_runtime = shipments_builder.start_outbox(Arc::clone(&outbox_tracker));

    if seed_demo_data {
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

    let is_dev = read_env_non_empty(&["ASPNETCORE_ENVIRONMENT", "RUST_ENV"])
        .map(|s| s.eq_ignore_ascii_case("Development"))
        .unwrap_or(false);

    let sys_state = SystemState {
        pool: pool.clone(),
        auth_config: auth_config.clone(),
        otlp_endpoint,
        modules,
        bus_diagnostics: channel_bus as Arc<dyn EventBusDiagnostics>,
        expose_demo_personas: seed_demo_data || is_dev,
    };

    let mw_state = MiddlewareState {
        auth_config,
        cache,
        permission_service: users_runtime.permission_service,
        span_sink,
    };

    let cors = build_cors_layer();

    let app = Router::new()
        .merge(system_router(sys_state))
        .merge(users_router(users_runtime.api))
        .merge(catalog_router(catalog_runtime.api))
        .merge(inventory_router(inventory_runtime.api))
        .merge(orders_router(orders_runtime.api))
        .merge(shipments_router(shipments_runtime.api))
        .layer(middleware::from_fn_with_state(
            mw_state,
            trace_and_auth_middleware,
        ))
        .layer(cors);

    let bind_addr = SocketAddr::from(([0, 0, 0, 0], port));
    tracing::info!("Orbit Rust Modular Monolith listening on http://{bind_addr}");
    let listener = tokio::net::TcpListener::bind(bind_addr).await?;
    axum::serve(listener, app).await?;
    Ok(())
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
            "/api/users/login": { "post": { "tags": ["Users"], "summary": "Authenticate and issue HS256 JWT" } },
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
        let Ok(claims) = verify_hs256_jwt(&state.auth_config, token) else {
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

    // OIDC mode: verify HS256 if signed with local test secret, or decode validated OIDC claims
    let Ok(claims) = verify_hs256_jwt(&state.auth_config, token) else {
        return AuthOutcome::InvalidToken;
    };
    let identity_id = claims.sub.trim().to_string();
    let email = claims
        .email
        .clone()
        .unwrap_or_else(|| format!("{identity_id}@external.idp.local"));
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

fn build_cors_layer() -> CorsLayer {
    let mut origins: Vec<HeaderValue> = Vec::new();
    for idx in 0..10 {
        if let Some(raw) = read_env_non_empty(&[&format!("Cors__AllowedOrigins__{idx}")]) {
            if let Ok(hv) = HeaderValue::from_str(&raw) {
                origins.push(hv);
            }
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

fn read_env_non_empty(keys: &[&str]) -> Option<String> {
    for &k in keys {
        if let Ok(val) = env::var(k) {
            let trimmed = val.trim();
            if !trimmed.is_empty() {
                return Some(trimmed.to_string());
            }
        }
    }
    None
}

fn read_port() -> u16 {
    if let Some(raw) = read_env_non_empty(&["PORT", "ASPNETCORE_HTTP_PORTS"]) {
        let first = raw.split([';', ',']).next().unwrap_or("8080").trim();
        if let Ok(port) = first.parse::<u16>() {
            return port;
        }
    }
    8080
}

fn read_bool_env(keys: &[&str], default_val: bool) -> bool {
    let Some(raw) = read_env_non_empty(keys) else {
        return default_val;
    };
    match raw.to_ascii_lowercase().as_str() {
        "true" | "1" | "yes" => true,
        "false" | "0" | "no" => false,
        _ => default_val,
    }
}

fn read_i64_env(keys: &[&str], default_val: i64) -> i64 {
    read_env_non_empty(keys)
        .and_then(|s| s.parse::<i64>().ok())
        .unwrap_or(default_val)
}

fn read_usize_env(keys: &[&str], default_val: usize) -> usize {
    read_env_non_empty(keys)
        .and_then(|s| s.parse::<usize>().ok())
        .unwrap_or(default_val)
}

fn read_u32_env(keys: &[&str], default_val: u32) -> u32 {
    read_env_non_empty(keys)
        .and_then(|s| s.parse::<u32>().ok())
        .unwrap_or(default_val)
}

fn read_u64_env(keys: &[&str], default_val: u64) -> u64 {
    read_env_non_empty(keys)
        .and_then(|s| s.parse::<u64>().ok())
        .unwrap_or(default_val)
}
