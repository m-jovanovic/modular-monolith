use std::collections::HashMap;
use std::fmt::Write;
use std::future::Future;
use std::str::FromStr;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, RwLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use argon2::password_hash::SaltString;
use argon2::{
    Algorithm as Argon2Algorithm, Argon2, Params, PasswordHash, PasswordHasher, PasswordVerifier,
    Version,
};
use async_trait::async_trait;
use chrono::{DateTime, Utc};
use jsonwebtoken::jwk::JwkSet;
use jsonwebtoken::{
    decode, decode_header, encode, Algorithm, DecodingKey, EncodingKey, Header, Validation,
};
use modular_monolith_common_application::{
    with_trace_parent, CacheService, DateTimeProvider, IntegrationEvent, RecordedSpan, SpanKind,
    SpanSink, W3cTraceContext,
};
use modular_monolith_common_domain::{AppError, AppResult};
use modular_monolith_common_event_bus::TypedIntegrationEventHandler;
use pbkdf2::pbkdf2_hmac;
use rand::Rng;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256, Sha512};

use sqlx::postgres::{PgConnectOptions, PgPoolOptions, PgSslMode};
use sqlx::{PgPool, Postgres, Row, Transaction};
use subtle::ConstantTimeEq;
use tokio::sync::{mpsc, Mutex};
use tokio::task::JoinHandle;
use uuid::Uuid;

pub fn external_identity_key(issuer: &str, subject: &str) -> String {
    let mut hash = Sha256::new();
    hash.update(issuer.as_bytes());
    hash.update([0]);
    hash.update(subject.as_bytes());
    let mut key = String::from("oidc:");
    for byte in hash.finalize() {
        write!(key, "{byte:02x}").expect("writing into a String cannot fail");
    }
    key
}

// ---------------------------------------------------------------------------
// 1. Clock & In-Memory TTL Cache
// ---------------------------------------------------------------------------

#[derive(Default)]
pub struct SystemDateTimeProvider;

impl DateTimeProvider for SystemDateTimeProvider {
    fn utc_now(&self) -> DateTime<Utc> {
        Utc::now()
    }
}

struct CacheEntry {
    value: serde_json::Value,
    expires_at: Instant,
}

#[derive(Default)]
pub struct InMemoryCacheService {
    entries: RwLock<HashMap<String, CacheEntry>>,
}

#[async_trait]
impl CacheService for InMemoryCacheService {
    async fn get_json(&self, key: &str) -> Option<serde_json::Value> {
        let now = Instant::now();
        if let Ok(guard) = self.entries.read() {
            if let Some(entry) = guard.get(key) {
                if entry.expires_at > now {
                    return Some(entry.value.clone());
                }
            }
        }
        None
    }

    async fn set_json(&self, key: &str, value: serde_json::Value, ttl: Duration) {
        if let Ok(mut guard) = self.entries.write() {
            guard.insert(
                key.to_string(),
                CacheEntry {
                    value,
                    expires_at: Instant::now() + ttl,
                },
            );
        }
    }

    async fn remove(&self, key: &str) {
        if let Ok(mut guard) = self.entries.write() {
            guard.remove(key);
        }
    }
}

// ---------------------------------------------------------------------------
// 2. Database Connection String Parsing (URL + ADO.NET / Npgsql Key-Value)
// ---------------------------------------------------------------------------

pub fn parse_pg_connect_options(raw: &str) -> Result<PgConnectOptions, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("Database connection string is empty.".to_string());
    }

    if trimmed.starts_with("postgres://") || trimmed.starts_with("postgresql://") {
        return PgConnectOptions::from_str(trimmed)
            .map_err(|e| format!("Invalid PostgreSQL URL: {e}"));
    }

    // Parse ADO.NET / Npgsql key-value connection string:
    // Host=postgres;Port=5432;Database=modular_monolith;Username=modular_monolith;Password=modular_monolith_dev_password;...
    let mut opts = PgConnectOptions::new();
    let mut found_any = false;

    for segment in trimmed.split(';') {
        let seg = segment.trim();
        if seg.is_empty() {
            continue;
        }
        let Some((raw_key, raw_val)) = seg.split_once('=') else {
            continue;
        };
        let key = raw_key.trim().to_ascii_lowercase();
        let val = raw_val.trim().trim_matches('"').trim_matches('\'');

        match key.as_str() {
            "host" | "server" | "data source" => {
                opts = opts.host(val);
                found_any = true;
            }
            "port" => {
                let port: u16 = val
                    .parse()
                    .map_err(|e| format!("Invalid Port '{val}' in connection string: {e}"))?;
                opts = opts.port(port);
                found_any = true;
            }
            "database" | "initial catalog" => {
                opts = opts.database(val);
                found_any = true;
            }
            "username" | "user id" | "userid" | "uid" | "user" => {
                opts = opts.username(val);
                found_any = true;
            }
            "password" | "pwd" => {
                opts = opts.password(val);
                found_any = true;
            }
            "ssl mode" | "sslmode" => {
                let mode = match val.to_ascii_lowercase().as_str() {
                    "disable" => PgSslMode::Disable,
                    "prefer" => PgSslMode::Prefer,
                    "require" => PgSslMode::Require,
                    "verifyca" | "verify-ca" => PgSslMode::VerifyCa,
                    "verifyfull" | "verify-full" => PgSslMode::VerifyFull,
                    _ => PgSslMode::Prefer,
                };
                opts = opts.ssl_mode(mode);
            }
            _ => {}
        }
    }

    if !found_any {
        return Err(
            "Connection string is neither a postgres:// URL nor a valid Host=... key-value string."
                .to_string(),
        );
    }

    Ok(opts)
}

pub async fn create_pg_pool(connection_string: &str) -> Result<PgPool, String> {
    let options = parse_pg_connect_options(connection_string)?;
    PgPoolOptions::new()
        .max_connections(32)
        .acquire_timeout(Duration::from_secs(15))
        .connect_with(options)
        .await
        .map_err(|e| format!("Failed to connect to PostgreSQL: {e}"))
}

pub async fn verify_zero_public_schema_tables(pool: &PgPool) -> Result<(), String> {
    let rows = sqlx::query(
        r#"
        SELECT table_name
        FROM information_schema.tables
        WHERE table_schema = 'public'
          AND table_type = 'BASE TABLE'
        ORDER BY table_name
        "#,
    )
    .fetch_all(pool)
    .await
    .map_err(|e| format!("Failed querying information_schema.tables: {e}"))?;

    if !rows.is_empty() {
        let names: Vec<String> = rows
            .into_iter()
            .map(|r| r.get::<String, _>("table_name"))
            .collect();
        return Err(format!(
            "Schema isolation violation: tables found in 'public' schema: {}",
            names.join(", ")
        ));
    }
    Ok(())
}

pub async fn check_schema_health(pool: &PgPool, schema: &str) -> Result<f64, String> {
    let start = Instant::now();
    let exists: bool = sqlx::query_scalar(
        r#"
        SELECT EXISTS (
            SELECT 1
            FROM information_schema.schemata
            WHERE schema_name = $1
        )
        "#,
    )
    .bind(schema)
    .fetch_one(pool)
    .await
    .map_err(|e| e.to_string())?;

    let elapsed_ms = (start.elapsed().as_secs_f64() * 1000.0 * 100.0).round() / 100.0;
    if exists {
        Ok(elapsed_ms)
    } else {
        Err(format!("Schema '{schema}' does not exist."))
    }
}

// ---------------------------------------------------------------------------
// 3. Registered Module Schema Descriptor
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RegisteredModuleSchema {
    pub module_name: String,
    pub schema_name: String,
    pub db_context: String,
}

// ---------------------------------------------------------------------------
// 4. Argon2id PHC Password Hasher (w/ Legacy PBKDF2 Fallback) & HS512 / OIDC JWKS JWT
// ---------------------------------------------------------------------------

const ARGON2_SALT_SIZE: usize = 16;
const ARGON2_HASH_SIZE: usize = 32;
const ARGON2_MEMORY_KIB: u32 = 19_456;
const ARGON2_ITERATIONS: u32 = 2;
const ARGON2_PARALLELISM: u32 = 1;

const LEGACY_PBKDF2_HASH_SIZE: usize = 32;
const LEGACY_PBKDF2_ITERATIONS: u32 = 100_000;

pub fn hash_password(password: &str) -> String {
    let mut salt = [0u8; ARGON2_SALT_SIZE];
    rand::rng().fill_bytes(&mut salt);
    hash_password_with_salt(password, &salt)
}

pub fn hash_password_with_salt(password: &str, salt: &[u8]) -> String {
    let salt_string =
        SaltString::encode_b64(salt).expect("salt encoding into PHC base64 must succeed");
    let params = Params::new(
        ARGON2_MEMORY_KIB,
        ARGON2_ITERATIONS,
        ARGON2_PARALLELISM,
        Some(ARGON2_HASH_SIZE),
    )
    .expect("valid Argon2id parameters");
    let argon2 = Argon2::new(Argon2Algorithm::Argon2id, Version::V0x13, params);
    argon2
        .hash_password(password.as_bytes(), &salt_string)
        .expect("Argon2id password hashing must succeed")
        .to_string()
}

pub fn verify_password(password: &str, encoded_hash: &str) -> bool {
    if encoded_hash.starts_with("$argon2id$") {
        return verify_password_argon2id(password, encoded_hash);
    }
    verify_password_legacy_pbkdf2(password, encoded_hash)
}

fn verify_password_argon2id(password: &str, encoded_hash: &str) -> bool {
    let Ok(parsed) = PasswordHash::new(encoded_hash) else {
        return false;
    };
    if parsed.algorithm != Argon2Algorithm::Argon2id.ident() {
        return false;
    }
    if parsed.version != Some(Version::V0x13 as u32) {
        return false;
    }
    let Some(m) = parsed.params.get("m").and_then(|v| v.decimal().ok()) else {
        return false;
    };
    let Some(t) = parsed.params.get("t").and_then(|v| v.decimal().ok()) else {
        return false;
    };
    let Some(p) = parsed.params.get("p").and_then(|v| v.decimal().ok()) else {
        return false;
    };
    if !(8..=524_288).contains(&m) || !(1..=32).contains(&t) || !(1..=16).contains(&p) {
        return false;
    }
    Argon2::default()
        .verify_password(password.as_bytes(), &parsed)
        .is_ok()
}

fn verify_password_legacy_pbkdf2(password: &str, encoded_hash: &str) -> bool {
    let Some((hash_hex, salt_hex)) = encoded_hash.split_once('-') else {
        return false;
    };
    if salt_hex.contains('-') {
        return false;
    }
    let Ok(expected_hash) = hex::decode(hash_hex) else {
        return false;
    };
    let Ok(salt) = hex::decode(salt_hex) else {
        return false;
    };
    if expected_hash.len() != LEGACY_PBKDF2_HASH_SIZE || salt.is_empty() {
        return false;
    }
    let mut computed = [0u8; LEGACY_PBKDF2_HASH_SIZE];
    pbkdf2_hmac::<Sha512>(
        password.as_bytes(),
        &salt,
        LEGACY_PBKDF2_ITERATIONS,
        &mut computed,
    );
    bool::from(expected_hash.as_slice().ct_eq(&computed))
}

pub fn is_known_insecure_jwt_secret(secret: &str) -> bool {
    let lower = secret.trim().to_ascii_lowercase();
    lower.is_empty()
        || lower.starts_with("modular-monolith-local-development-jwt-signing-key")
        || lower.starts_with("replace-with-")
        || lower.contains("change-in-production")
}

#[derive(Debug, Clone)]
pub struct AuthConfig {
    pub mode: String,
    pub oidc_authority: Option<String>,
    pub oidc_audience: Option<String>,
    pub oidc_metadata_address: Option<String>,
    pub oidc_require_https_metadata: bool,
    pub oidc_auto_provision_users: bool,
    pub jwt_issuer: String,
    pub jwt_audience: String,
    pub jwt_secret_key: String,
    pub jwt_expiration_minutes: i64,
}

impl AuthConfig {
    pub fn is_oidc_mode(&self) -> bool {
        self.mode.eq_ignore_ascii_case("Oidc")
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct JwtClaims {
    pub sub: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub modular_monolith_uid: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub nameid: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub email: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub given_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub family_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(default)]
    pub jti: String,
    pub iss: String,
    #[serde(default)]
    pub aud: serde_json::Value,
    #[serde(default)]
    pub iat: usize,
    pub exp: usize,
    #[serde(default)]
    pub roles: Vec<String>,
}

pub fn issue_hs512_jwt(
    config: &AuthConfig,
    user_id: Uuid,
    identity_id: &str,
    email: &str,
    roles: &[String],
) -> AppResult<String> {
    let now = Utc::now().timestamp().max(0) as usize;
    let exp = now + (config.jwt_expiration_minutes.max(1) as usize) * 60;
    let claims = JwtClaims {
        sub: user_id.to_string(),
        modular_monolith_uid: Some(user_id.to_string()),
        nameid: Some(identity_id.to_string()),
        email: Some(email.to_string()),
        given_name: None,
        family_name: None,
        name: None,
        jti: Uuid::new_v4().to_string(),
        iss: config.jwt_issuer.clone(),
        aud: serde_json::Value::String(config.jwt_audience.clone()),
        iat: now,
        exp,
        roles: roles.to_vec(),
    };
    encode(
        &Header::new(Algorithm::HS512),
        &claims,
        &EncodingKey::from_secret(config.jwt_secret_key.as_bytes()),
    )
    .map_err(|e| AppError::failure("Auth.TokenIssueFailed", e.to_string()))
}

pub fn verify_hs512_jwt(config: &AuthConfig, token: &str) -> Result<JwtClaims, String> {
    let mut validation = Validation::new(Algorithm::HS512);
    validation.leeway = 30;
    validation.validate_exp = true;
    validation.validate_nbf = true;
    validation.set_required_spec_claims(&["exp", "iss", "aud", "sub"]);
    validation.set_issuer(&[&config.jwt_issuer]);
    validation.set_audience(&[&config.jwt_audience]);

    decode::<JwtClaims>(
        token,
        &DecodingKey::from_secret(config.jwt_secret_key.as_bytes()),
        &validation,
    )
    .map(|data| data.claims)
    .map_err(|e| e.to_string())
}

#[derive(Debug, Deserialize)]
struct OidcDiscoveryDocument {
    issuer: String,
    jwks_uri: String,
}

struct CachedOidcJwks {
    issuer: String,
    jwks: JwkSet,
    expires_at: Instant,
}

pub struct OidcJwtVerifier {
    authority: String,
    audience: Option<String>,
    metadata_address: Option<String>,
    require_https_metadata: bool,
    http: reqwest::Client,
    cache: tokio::sync::RwLock<Option<CachedOidcJwks>>,
}

impl OidcJwtVerifier {
    pub fn new(authority: String, audience: Option<String>, require_https_metadata: bool) -> Self {
        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(10))
            .build()
            .unwrap_or_else(|_| reqwest::Client::new());
        Self {
            authority: authority.trim().trim_end_matches('/').to_string(),
            audience: audience.filter(|a| !a.trim().is_empty()),
            metadata_address: None,
            require_https_metadata,
            http,
            cache: tokio::sync::RwLock::new(None),
        }
    }

    pub fn with_metadata_address(mut self, metadata_address: Option<String>) -> Self {
        self.metadata_address = metadata_address
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());
        self
    }

    pub async fn verify_token(&self, token: &str) -> Result<JwtClaims, String> {
        let header = decode_header(token).map_err(|e| format!("Invalid JWT header: {e}"))?;
        let allowed_algs = [
            Algorithm::RS256,
            Algorithm::RS384,
            Algorithm::RS512,
            Algorithm::PS256,
            Algorithm::PS384,
            Algorithm::PS512,
            Algorithm::ES256,
            Algorithm::ES384,
            Algorithm::EdDSA,
        ];
        if !allowed_algs.contains(&header.alg) {
            return Err(format!(
                "Disallowed OIDC signing algorithm '{:?}' (asymmetric JWKS required).",
                header.alg
            ));
        }

        let (issuer, jwk) = self.resolve_jwk(header.kid.as_deref()).await?;
        let decoding_key =
            DecodingKey::from_jwk(&jwk).map_err(|e| format!("Invalid JWK key: {e}"))?;

        let mut validation = Validation::new(header.alg);
        validation.leeway = 30;
        validation.validate_exp = true;
        validation.validate_nbf = true;
        validation.set_issuer(&[&issuer]);
        let aud = self.audience.as_ref().ok_or("Missing OIDC audience")?;
        validation.set_audience(&[aud]);
        validation.set_required_spec_claims(&["exp", "iss", "aud", "sub"]);

        decode::<JwtClaims>(token, &decoding_key, &validation)
            .map(|data| data.claims)
            .map_err(|e| format!("OIDC JWT verification failed: {e}"))
    }

    async fn resolve_jwk(
        &self,
        kid: Option<&str>,
    ) -> Result<(String, jsonwebtoken::jwk::Jwk), String> {
        if let Some((issuer, jwk)) = self.find_in_cache(kid).await {
            return Ok((issuer, jwk));
        }
        let refreshed = self.fetch_discovery_and_jwks().await?;
        let issuer = refreshed.issuer.clone();
        let found = select_jwk(&refreshed.jwks, kid);
        *self.cache.write().await = Some(refreshed);
        found
            .map(|k| (issuer, k))
            .ok_or_else(|| "Matching JWK not found in OIDC JWKS document.".to_string())
    }

    async fn find_in_cache(&self, kid: Option<&str>) -> Option<(String, jsonwebtoken::jwk::Jwk)> {
        let guard = self.cache.read().await;
        let cached = guard.as_ref()?;
        if cached.expires_at <= Instant::now() {
            return None;
        }
        select_jwk(&cached.jwks, kid).map(|k| (cached.issuer.clone(), k))
    }

    async fn fetch_discovery_and_jwks(&self) -> Result<CachedOidcJwks, String> {
        if self.authority.is_empty() {
            return Err("OIDC authority is not configured.".to_string());
        }
        if self.require_https_metadata
            && !self.authority.to_ascii_lowercase().starts_with("https://")
        {
            return Err(
                "OIDC authority must use HTTPS when RequireHttpsMetadata is enabled.".to_string(),
            );
        }

        let discovery_url = match &self.metadata_address {
            Some(addr) => addr.clone(),
            None => format!("{}/.well-known/openid-configuration", self.authority),
        };
        if self.require_https_metadata
            && !discovery_url.to_ascii_lowercase().starts_with("https://")
        {
            return Err(
                "OIDC metadata URL must use HTTPS when RequireHttpsMetadata is enabled."
                    .to_string(),
            );
        }

        let discovery: OidcDiscoveryDocument = self
            .http
            .get(&discovery_url)
            .send()
            .await
            .map_err(|e| format!("OIDC discovery request failed: {e}"))?
            .error_for_status()
            .map_err(|e| format!("OIDC discovery returned error status: {e}"))?
            .json()
            .await
            .map_err(|e| format!("Invalid OIDC discovery JSON: {e}"))?;

        if self.require_https_metadata
            && !discovery
                .jwks_uri
                .to_ascii_lowercase()
                .starts_with("https://")
        {
            return Err(
                "OIDC jwks_uri must use HTTPS when RequireHttpsMetadata is enabled.".to_string(),
            );
        }

        let jwks: JwkSet = self
            .http
            .get(&discovery.jwks_uri)
            .send()
            .await
            .map_err(|e| format!("OIDC JWKS request failed: {e}"))?
            .error_for_status()
            .map_err(|e| format!("OIDC JWKS returned error status: {e}"))?
            .json()
            .await
            .map_err(|e| format!("Invalid OIDC JWKS JSON: {e}"))?;

        Ok(CachedOidcJwks {
            issuer: discovery.issuer,
            jwks,
            expires_at: Instant::now() + Duration::from_secs(300),
        })
    }
}

fn select_jwk(jwks: &JwkSet, kid: Option<&str>) -> Option<jsonwebtoken::jwk::Jwk> {
    if let Some(target_kid) = kid {
        return jwks.find(target_kid).cloned();
    }
    if jwks.keys.len() == 1 {
        return jwks.keys.first().cloned();
    }
    None
}

// ---------------------------------------------------------------------------
// 5. Scoped PostgreSQL Transaction Context + Outbox + Inbox Infrastructure
// ---------------------------------------------------------------------------

pub struct SharedModuleTx {
    pub schema: &'static str,
    pub tx: Mutex<Option<Transaction<'static, Postgres>>>,
    pub wrote_outbox: AtomicBool,
}

tokio::task_local! {
    static ACTIVE_MODULE_TX: Arc<SharedModuleTx>;
}

pub fn try_active_module_tx(schema: &str) -> Option<Arc<SharedModuleTx>> {
    ACTIVE_MODULE_TX
        .try_with(|ctx| {
            if ctx.schema == schema {
                Some(Arc::clone(ctx))
            } else {
                None
            }
        })
        .ok()
        .flatten()
}

pub async fn run_in_module_tx<F, T>(
    pool: &PgPool,
    schema: &'static str,
    wakeup: &OutboxWakeupSignal,
    fut: F,
) -> AppResult<T>
where
    F: Future<Output = AppResult<T>>,
{
    if try_active_module_tx(schema).is_some() {
        return fut.await;
    }

    let tx = pool
        .begin()
        .await
        .map_err(|e| AppError::failure("Database.BeginTx", e.to_string()))?;
    let shared = Arc::new(SharedModuleTx {
        schema,
        tx: Mutex::new(Some(tx)),
        wrote_outbox: AtomicBool::new(false),
    });

    let result = ACTIVE_MODULE_TX.scope(Arc::clone(&shared), fut).await;
    match result {
        Ok(val) => {
            let tx_opt = shared.tx.lock().await.take();
            if let Some(tx) = tx_opt {
                tx.commit()
                    .await
                    .map_err(|e| AppError::failure("Database.CommitTx", e.to_string()))?;
            }
            if shared.wrote_outbox.load(Ordering::SeqCst) {
                wakeup.pulse();
            }
            Ok(val)
        }
        Err(err) => Err(err),
    }
}

#[derive(Clone)]
pub struct OutboxWakeupSignal {
    sender: mpsc::Sender<()>,
    receiver: Arc<Mutex<mpsc::Receiver<()>>>,
}

impl Default for OutboxWakeupSignal {
    fn default() -> Self {
        Self::new()
    }
}

impl OutboxWakeupSignal {
    pub fn new() -> Self {
        let (sender, receiver) = mpsc::channel(1);
        Self {
            sender,
            receiver: Arc::new(Mutex::new(receiver)),
        }
    }

    pub fn pulse(&self) {
        let _ = self.sender.try_send(());
    }

    pub async fn wait_or_timeout(&self, fallback: Duration) {
        let mut guard = self.receiver.lock().await;
        let _ = tokio::time::timeout(fallback, guard.recv()).await;
    }
}

#[derive(Default)]
pub struct OutboxActivityTracker {
    in_flight_batches: AtomicUsize,
}

impl OutboxActivityTracker {
    pub fn is_busy(&self) -> bool {
        self.in_flight_batches.load(Ordering::SeqCst) > 0
    }

    pub fn enter_batch(&self) {
        self.in_flight_batches.fetch_add(1, Ordering::SeqCst);
    }

    pub fn exit_batch(&self) {
        self.in_flight_batches.fetch_sub(1, Ordering::SeqCst);
    }
}

#[derive(Clone, Copy)]
pub struct ModuleMessagingSql {
    pub schema: &'static str,
    pub context_name: &'static str,
    pub insert_outbox: &'static str,
    pub select_pending_outbox: &'static str,
    pub check_outbox_consumer: &'static str,
    pub insert_outbox_consumer: &'static str,
    pub mark_outbox_processed: &'static str,
    pub check_inbox_consumer: &'static str,
    pub insert_inbox_message: &'static str,
    pub insert_inbox_consumer: &'static str,
}

#[macro_export]
macro_rules! define_module_messaging_sql {
    ($schema:literal, $context_name:literal) => {
        $crate::ModuleMessagingSql {
            schema: $schema,
            context_name: $context_name,
            insert_outbox: concat!(
                "INSERT INTO ",
                $schema,
                ".outbox_messages (id, type, content, trace_parent, occurred_on_utc, processed_on_utc, error) VALUES ($1, $2, $3, $4, $5, NULL, NULL)"
            ),
            select_pending_outbox: concat!(
                "SELECT id, type, content, trace_parent, occurred_on_utc FROM ",
                $schema,
                ".outbox_messages WHERE (processed_on_utc IS NULL OR error IS NOT NULL) AND id <> ALL($1::uuid[]) ORDER BY (error IS NOT NULL), occurred_on_utc ASC LIMIT 25"
            ),
            check_outbox_consumer: concat!(
                "SELECT EXISTS (SELECT 1 FROM ",
                $schema,
                ".outbox_message_consumers WHERE outbox_message_id = $1 AND (name = $2 OR right(name, length($2) + 1) = '.' || $2))"
            ),
            insert_outbox_consumer: concat!(
                "INSERT INTO ",
                $schema,
                ".outbox_message_consumers (outbox_message_id, name) VALUES ($1, $2) ON CONFLICT (outbox_message_id, name) DO NOTHING"
            ),
            mark_outbox_processed: concat!(
                "UPDATE ",
                $schema,
                ".outbox_messages SET processed_on_utc = $2, error = $3 WHERE id = $1"
            ),
            check_inbox_consumer: concat!(
                "SELECT EXISTS (SELECT 1 FROM ",
                $schema,
                ".inbox_message_consumers WHERE inbox_message_id = $1 AND (name = $2 OR name = $3 OR right(name, length($3) + 1) = '.' || $3))"
            ),
            insert_inbox_message: concat!(
                "INSERT INTO ",
                $schema,
                ".inbox_messages (id, type, content, occurred_on_utc, processed_on_utc) VALUES ($1, $2, $3, $4, $5) ON CONFLICT (id) DO NOTHING"
            ),
            insert_inbox_consumer: concat!(
                "INSERT INTO ",
                $schema,
                ".inbox_message_consumers (inbox_message_id, name) VALUES ($1, $2) ON CONFLICT DO NOTHING"
            ),
        }
    };
}

fn normalize_event_payload(value: &mut serde_json::Value) {
    match value {
        serde_json::Value::Object(object) => {
            for (key, mut item) in std::mem::take(object) {
                let mut name = String::with_capacity(key.len());
                let mut upper = false;
                for c in key.chars() {
                    if c == '_' {
                        upper = true;
                    } else if upper {
                        name.push(c.to_ascii_uppercase());
                        upper = false;
                    } else if name.is_empty() {
                        name.push(c.to_ascii_lowercase());
                    } else {
                        name.push(c);
                    }
                }
                normalize_event_payload(&mut item);
                object.insert(name, item);
            }
        }
        serde_json::Value::Array(items) => items.iter_mut().for_each(normalize_event_payload),
        _ => {}
    }
}

pub async fn insert_outbox_events_in_tx(
    tx: &mut Transaction<'_, Postgres>,
    sql: &ModuleMessagingSql,
    events: &[modular_monolith_common_domain::DomainEventEnvelope],
) -> AppResult<bool> {
    if events.is_empty() {
        return Ok(false);
    }
    let trace_parent = modular_monolith_common_application::current_trace_parent();
    for ev in events {
        sqlx::query(sql.insert_outbox)
            .bind(ev.id)
            .bind(format!("{}.v1", ev.event_type))
            .bind(&ev.content)
            .bind(&trace_parent)
            .bind(ev.occurred_on_utc)
            .execute(&mut **tx)
            .await
            .map_err(|e| AppError::failure("Outbox.InsertFailed", e.to_string()))?;
    }
    Ok(true)
}

#[async_trait]
pub trait ModuleOutboxDispatcher: Send + Sync + 'static {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str>;

    async fn dispatch(
        &self,
        handler_name: &str,
        event_id: Uuid,
        event_type: &str,
        occurred_on_utc: DateTime<Utc>,
        content: &serde_json::Value,
    ) -> AppResult<()>;
}

pub fn spawn_module_outbox_processor(
    pool: PgPool,
    sql: ModuleMessagingSql,
    wakeup: OutboxWakeupSignal,
    tracker: Arc<OutboxActivityTracker>,
    dispatcher: Arc<dyn ModuleOutboxDispatcher>,
    span_sink: Option<Arc<dyn SpanSink>>,
) -> JoinHandle<()> {
    tokio::spawn(async move {
        loop {
            let mut deferred = Vec::new();
            loop {
                match process_outbox_batch(
                    &pool,
                    &sql,
                    &tracker,
                    dispatcher.as_ref(),
                    span_sink.as_deref(),
                    &mut deferred,
                )
                .await
                {
                    Ok(25) => continue,
                    Ok(_) => break,
                    Err(err) => {
                        tracing::warn!(
                            context = sql.context_name,
                            error = %err,
                            "Outbox poll cycle encountered an error; will retry"
                        );
                        break;
                    }
                }
            }

            wakeup.wait_or_timeout(Duration::from_secs(2)).await;
        }
    })
}

async fn process_outbox_batch(
    pool: &PgPool,
    sql: &ModuleMessagingSql,
    tracker: &OutboxActivityTracker,
    dispatcher: &dyn ModuleOutboxDispatcher,
    span_sink: Option<&dyn SpanSink>,
    deferred: &mut Vec<Uuid>,
) -> Result<usize, String> {
    tracker.enter_batch();
    let result = async {
        let rows = sqlx::query(sql.select_pending_outbox)
            .bind(&*deferred)
            .fetch_all(pool)
            .await
            .map_err(|e| e.to_string())?;

        if rows.is_empty() {
            return Ok(0);
        }

        let selected = rows.len();
        for row in rows {
            let id: Uuid = row.get("id");
            let event_type: String = row.get("type");
            let mut content: serde_json::Value = row.get("content");
            normalize_event_payload(&mut content);
            let trace_parent: Option<String> = row.get("trace_parent");
            let occurred_on_utc: DateTime<Utc> = row.get("occurred_on_utc");

            let parent_ctx = trace_parent
                .as_deref()
                .and_then(W3cTraceContext::parse_traceparent)
                .unwrap_or_else(W3cTraceContext::generate_root);
            let (outbox_ctx, parent_span_id) = parent_ctx.child_span();
            let outbox_tp = outbox_ctx.to_traceparent();
            let start_ns = unix_time_nanos();

            let mut failure: Option<String> = None;
            let unversioned = event_type.strip_suffix(".v1").unwrap_or(&event_type);
            let name = unversioned.rsplit('.').next().unwrap_or(unversioned);
            let handler_names = dispatcher.handlers_for(name);
            if handler_names.is_empty() {
                failure = Some(format!("Unregistered event type: {event_type}"));
            }

            for handler_name in handler_names {
                let already_handled: bool = sqlx::query_scalar(sql.check_outbox_consumer)
                    .bind(id)
                    .bind(handler_name)
                    .fetch_one(pool)
                    .await
                    .map_err(|e| e.to_string())?;

                if already_handled {
                    continue;
                }

                let dispatch_res = with_trace_parent(
                    Some(outbox_tp.clone()),
                    dispatcher.dispatch(handler_name, id, &event_type, occurred_on_utc, &content),
                )
                .await;

                match dispatch_res {
                    Ok(()) => {
                        sqlx::query(sql.insert_outbox_consumer)
                            .bind(id)
                            .bind(handler_name)
                            .execute(pool)
                            .await
                            .map_err(|e| e.to_string())?;
                    }
                    Err(err) => {
                        failure = Some(err.to_string());
                        break;
                    }
                }
            }

            let end_ns = unix_time_nanos();
            if let Some(sink) = span_sink {
                sink.record_span(RecordedSpan {
                    trace_id: outbox_ctx.trace_id,
                    span_id: outbox_ctx.span_id,
                    parent_span_id: Some(parent_span_id),
                    name: format!("outbox.dispatch {}", sql.context_name),
                    kind: SpanKind::Producer,
                    start_time_unix_nano: start_ns,
                    end_time_unix_nano: end_ns,
                    status_error: failure.clone(),
                    attributes: vec![
                        ("messaging.outbox.context".into(), sql.context_name.into()),
                        ("messaging.message.id".into(), id.to_string()),
                        ("messaging.domain_event.type".into(), event_type.clone()),
                    ],
                });
            }

            let processed = failure.is_none().then(Utc::now);
            if failure.is_some() {
                deferred.push(id);
            }
            let truncated_err =
                failure.map(|message| message.chars().take(1950).collect::<String>());

            sqlx::query(sql.mark_outbox_processed)
                .bind(id)
                .bind(processed)
                .bind(truncated_err)
                .execute(pool)
                .await
                .map_err(|e| e.to_string())?;
        }

        Ok(selected)
    }
    .await;

    tracker.exit_batch();
    result
}

pub struct IdempotentInboxHandler<E, H> {
    pool: PgPool,
    sql: ModuleMessagingSql,
    wakeup: OutboxWakeupSignal,
    consumer_name: &'static str,
    inner: Arc<H>,
    span_sink: Option<Arc<dyn SpanSink>>,
    _marker: std::marker::PhantomData<fn() -> E>,
}

impl<E, H> IdempotentInboxHandler<E, H> {
    pub fn new(
        pool: PgPool,
        sql: ModuleMessagingSql,
        wakeup: OutboxWakeupSignal,
        consumer_name: &'static str,
        inner: Arc<H>,
        span_sink: Option<Arc<dyn SpanSink>>,
    ) -> Arc<Self> {
        Arc::new(Self {
            pool,
            sql,
            wakeup,
            consumer_name,
            inner,
            span_sink,
            _marker: std::marker::PhantomData,
        })
    }
}

#[async_trait]
impl<E, H> TypedIntegrationEventHandler<E> for IdempotentInboxHandler<E, H>
where
    E: IntegrationEvent,
    H: TypedIntegrationEventHandler<E>,
{
    async fn handle(&self, event: E) -> Result<(), String> {
        let parent_ctx = modular_monolith_common_application::current_trace_parent()
            .as_deref()
            .and_then(W3cTraceContext::parse_traceparent)
            .unwrap_or_else(W3cTraceContext::generate_root);
        let (inbox_ctx, parent_span_id) = parent_ctx.child_span();
        let inbox_tp = inbox_ctx.to_traceparent();
        let start_ns = unix_time_nanos();

        let event_id = event.event_id();
        let occurred = event.occurred_on_utc();
        let content_json =
            serde_json::to_value(&event).map_err(|e| format!("Inbox serialize error: {e}"))?;

        let mut tx = self
            .pool
            .begin()
            .await
            .map_err(|e| format!("Inbox begin tx error: {e}"))?;

        let already_consumed: bool = sqlx::query_scalar(self.sql.check_inbox_consumer)
            .bind(event_id)
            .bind(self.consumer_name)
            .bind(format!("{}Handler", E::EVENT_TYPE_NAME))
            .fetch_one(&mut *tx)
            .await
            .map_err(|e| format!("Inbox consumer check error: {e}"))?;

        if already_consumed {
            let _ = tx.rollback().await;
            if let Some(sink) = &self.span_sink {
                sink.record_span(RecordedSpan {
                    trace_id: inbox_ctx.trace_id,
                    span_id: inbox_ctx.span_id,
                    parent_span_id: Some(parent_span_id),
                    name: format!("inbox.consume {}", self.consumer_name),
                    kind: SpanKind::Internal,
                    start_time_unix_nano: start_ns,
                    end_time_unix_nano: unix_time_nanos(),
                    status_error: None,
                    attributes: vec![
                        ("messaging.inbox.consumer".into(), self.consumer_name.into()),
                        ("messaging.message.id".into(), event_id.to_string()),
                        ("messaging.inbox.duplicate_skipped".into(), "true".into()),
                    ],
                });
            }
            return Ok(());
        }

        sqlx::query(self.sql.insert_inbox_message)
            .bind(event_id)
            .bind(E::EVENT_TYPE_NAME)
            .bind(&content_json)
            .bind(occurred)
            .bind(Utc::now())
            .execute(&mut *tx)
            .await
            .map_err(|e| format!("Inbox message insert error: {e}"))?;

        let claimed = sqlx::query(self.sql.insert_inbox_consumer)
            .bind(event_id)
            .bind(self.consumer_name)
            .execute(&mut *tx)
            .await
            .map_err(|e| format!("Inbox consumer insert error: {e}"))?;

        if claimed.rows_affected() == 0 {
            tx.commit().await.map_err(|e| e.to_string())?;
            return Ok(());
        }

        let shared = Arc::new(SharedModuleTx {
            schema: self.sql.schema,
            tx: Mutex::new(Some(tx)),
            wrote_outbox: AtomicBool::new(false),
        });

        let inner = Arc::clone(&self.inner);
        let run_res = ACTIVE_MODULE_TX
            .scope(
                Arc::clone(&shared),
                with_trace_parent(Some(inbox_tp), async move { inner.handle(event).await }),
            )
            .await;

        let end_ns = unix_time_nanos();
        match run_res {
            Ok(()) => {
                if let Some(tx_to_commit) = shared.tx.lock().await.take() {
                    tx_to_commit
                        .commit()
                        .await
                        .map_err(|e| format!("Inbox commit tx error: {e}"))?;
                }
                if shared.wrote_outbox.load(Ordering::SeqCst) {
                    self.wakeup.pulse();
                }
                if let Some(sink) = &self.span_sink {
                    sink.record_span(RecordedSpan {
                        trace_id: inbox_ctx.trace_id,
                        span_id: inbox_ctx.span_id,
                        parent_span_id: Some(parent_span_id),
                        name: format!("inbox.consume {}", self.consumer_name),
                        kind: SpanKind::Internal,
                        start_time_unix_nano: start_ns,
                        end_time_unix_nano: end_ns,
                        status_error: None,
                        attributes: vec![
                            ("messaging.inbox.consumer".into(), self.consumer_name.into()),
                            ("messaging.message.id".into(), event_id.to_string()),
                        ],
                    });
                }
                Ok(())
            }
            Err(err_msg) => {
                if let Some(tx_to_rollback) = shared.tx.lock().await.take() {
                    let _ = tx_to_rollback.rollback().await;
                }
                if let Some(sink) = &self.span_sink {
                    sink.record_span(RecordedSpan {
                        trace_id: inbox_ctx.trace_id,
                        span_id: inbox_ctx.span_id,
                        parent_span_id: Some(parent_span_id),
                        name: format!("inbox.consume {}", self.consumer_name),
                        kind: SpanKind::Internal,
                        start_time_unix_nano: start_ns,
                        end_time_unix_nano: end_ns,
                        status_error: Some(err_msg.clone()),
                        attributes: vec![
                            ("messaging.inbox.consumer".into(), self.consumer_name.into()),
                            ("messaging.message.id".into(), event_id.to_string()),
                        ],
                    });
                }
                Err(err_msg)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 6. Async Non-Blocking OTLP HTTP Trace Exporter (/v1/traces JSON)
// ---------------------------------------------------------------------------

pub struct OtlpHttpExporter {
    sender: mpsc::Sender<RecordedSpan>,
}

impl OtlpHttpExporter {
    pub fn start(service_name: String, raw_endpoint: &str) -> Option<Arc<Self>> {
        let trimmed = raw_endpoint.trim();
        if trimmed.is_empty() {
            return None;
        }
        let traces_url = if trimmed.ends_with("/v1/traces") {
            trimmed.to_string()
        } else {
            format!("{}/v1/traces", trimmed.trim_end_matches('/'))
        };

        let (sender, mut receiver) = mpsc::channel::<RecordedSpan>(2048);
        let client = reqwest::Client::builder()
            .timeout(Duration::from_secs(3))
            .build()
            .ok()?;

        tokio::spawn(async move {
            let mut batch: Vec<RecordedSpan> = Vec::with_capacity(64);
            loop {
                let first = receiver.recv().await;
                let Some(span) = first else {
                    break;
                };
                batch.push(span);
                while batch.len() < 64 {
                    match receiver.try_recv() {
                        Ok(next_span) => batch.push(next_span),
                        Err(_) => break,
                    }
                }
                let payload = build_otlp_json_payload(&service_name, &batch);
                batch.clear();
                let _ = client.post(&traces_url).json(&payload).send().await;
            }
        });

        Some(Arc::new(Self { sender }))
    }
}

impl SpanSink for OtlpHttpExporter {
    fn record_span(&self, span: RecordedSpan) {
        let _ = self.sender.try_send(span);
    }
}

fn build_otlp_json_payload(service_name: &str, spans: &[RecordedSpan]) -> serde_json::Value {
    let otlp_spans: Vec<serde_json::Value> = spans
        .iter()
        .map(|s| {
            let attrs: Vec<serde_json::Value> = s
                .attributes
                .iter()
                .map(|(k, v)| {
                    serde_json::json!({
                        "key": k,
                        "value": { "stringValue": v }
                    })
                })
                .collect();

            let status = match &s.status_error {
                Some(msg) => serde_json::json!({ "code": 2, "message": msg }),
                None => serde_json::json!({ "code": 1 }),
            };

            let mut obj = serde_json::json!({
                "traceId": s.trace_id,
                "spanId": s.span_id,
                "name": s.name,
                "kind": s.kind as u8,
                "startTimeUnixNano": s.start_time_unix_nano.to_string(),
                "endTimeUnixNano": s.end_time_unix_nano.to_string(),
                "attributes": attrs,
                "status": status
            });
            if let Some(parent) = &s.parent_span_id {
                obj["parentSpanId"] = serde_json::Value::String(parent.clone());
            }
            obj
        })
        .collect();

    serde_json::json!({
        "resourceSpans": [{
            "resource": {
                "attributes": [{
                    "key": "service.name",
                    "value": { "stringValue": service_name }
                }]
            },
            "scopeSpans": [{
                "scope": { "name": "ModularMonolith.Rust" },
                "spans": otlp_spans
            }]
        }]
    })
}

pub fn unix_time_nanos() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0)
}

// ---------------------------------------------------------------------------
// 7. Unit Tests (PBKDF2 Cross-Runtime Test Vector + Connection Strings + JWT)
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    #[test]
    fn external_identity_keys_bind_the_verified_issuer_to_the_subject() {
        let key = super::external_identity_key("https://identity.example", "subject");
        assert_eq!(
            key,
            "oidc:4df92be163a5ed55425716fd4944d9a75cf3a401f9205417738c0fbb9b59e95b"
        );
        assert_ne!(
            key,
            super::external_identity_key("https://other.example", "subject")
        );
    }

    use super::*;

    #[test]
    fn argon2id_phc_and_legacy_pbkdf2_match_canonical_cross_runtime_vectors() {
        let salt = hex::decode("000102030405060708090A0B0C0D0E0F").expect("valid salt hex");
        let encoded = hash_password_with_salt("Demo!Admin123", &salt);
        assert_eq!(
            encoded,
            "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY"
        );
        assert!(verify_password("Demo!Admin123", &encoded));
        assert!(!verify_password("WrongPassword!", &encoded));

        let legacy_pbkdf2 =
            "052FA53CFC3153F254681FEAA8AD99823A64DF0C897AA211AC06E8236D1A56BF-000102030405060708090A0B0C0D0E0F";
        assert!(verify_password("Demo!Admin123", legacy_pbkdf2));
        assert!(!verify_password("WrongPassword!", legacy_pbkdf2));

        assert!(!verify_password("Demo!Admin123", "$argon2id$v=18$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY"));
        assert!(!verify_password("Demo!Admin123", "$argon2id$v=19$m=4,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY"));
        assert!(!verify_password("Demo!Admin123", "$argon2id$invalid"));
    }

    #[test]
    fn parses_both_postgres_url_and_adonet_connection_strings() {
        let url_opts =
            parse_pg_connect_options("postgres://modular_monolith:modular_monolith_dev_password@localhost:5432/modular_monolith")
                .expect("valid postgres URL");
        assert_eq!(url_opts.get_host(), "localhost");
        assert_eq!(url_opts.get_port(), 5432);
        assert_eq!(url_opts.get_username(), "modular_monolith");
        assert_eq!(url_opts.get_database(), Some("modular_monolith"));

        let ado_opts = parse_pg_connect_options(
            "Host=postgres;Port=15431;Database=modular_monolith;Username=modular_monolith;Password=modular_monolith_dev_password;Include Error Detail=true",
        )
        .expect("valid ADO.NET connection string");
        assert_eq!(ado_opts.get_host(), "postgres");
        assert_eq!(ado_opts.get_port(), 15431);
        assert_eq!(ado_opts.get_username(), "modular_monolith");
        assert_eq!(ado_opts.get_database(), Some("modular_monolith"));
    }

    #[test]
    fn hs512_jwt_roundtrip_and_secret_validation_succeed() {
        let cfg = AuthConfig {
            mode: "LocalJwt".into(),
            oidc_authority: None,
            oidc_audience: None,
            oidc_metadata_address: None,
            oidc_require_https_metadata: true,
            oidc_auto_provision_users: true,
            jwt_issuer: "modular-monolith-api".into(),
            jwt_audience: "modular-monolith-web".into(),
            jwt_secret_key: "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef-test"
                .into(),
            jwt_expiration_minutes: 60,
        };
        let uid = Uuid::new_v4();
        let token = issue_hs512_jwt(
            &cfg,
            uid,
            &uid.to_string(),
            "admin@example.com",
            &["Admin".to_string()],
        )
        .expect("token issued");
        let claims = verify_hs512_jwt(&cfg, &token).expect("token verified");
        assert_eq!(claims.sub, uid.to_string());
        assert_eq!(claims.email.as_deref(), Some("admin@example.com"));
        assert!(!cfg.is_oidc_mode());
        assert!(verify_hs512_jwt(&cfg, "not.a.valid.jwt").is_err());

        assert!(is_known_insecure_jwt_secret(
            "modular-monolith-local-development-jwt-signing-key-do-not-use-in-production-64b!"
        ));
        assert!(is_known_insecure_jwt_secret("replace-with-random-key"));
        assert!(!is_known_insecure_jwt_secret(&cfg.jwt_secret_key));

        let oidc_cfg = AuthConfig {
            mode: "Oidc".into(),
            ..cfg
        };
        assert!(oidc_cfg.is_oidc_mode());
    }

    #[tokio::test]
    async fn cache_clock_wakeup_tracker_password_and_otlp_helpers_work() {
        let clock = SystemDateTimeProvider;
        let _ = clock.utc_now();
        assert!(unix_time_nanos() > 0);
        assert!(try_active_module_tx("users").is_none());

        let cache = InMemoryCacheService::default();
        assert!(cache.get_json("missing").await.is_none());
        cache
            .set_json(
                "k1",
                serde_json::json!({"ok": true}),
                Duration::from_secs(10),
            )
            .await;
        assert_eq!(cache.get_json("k1").await.unwrap()["ok"], true);
        cache.remove("k1").await;
        assert!(cache.get_json("k1").await.is_none());

        cache
            .set_json("exp", serde_json::json!(1), Duration::from_millis(1))
            .await;
        tokio::time::sleep(Duration::from_millis(10)).await;
        assert!(cache.get_json("exp").await.is_none());

        let random_hash = hash_password("MySecret!123");
        assert!(random_hash.starts_with("$argon2id$v=19$m=19456,t=2,p=1$"));
        assert!(verify_password("MySecret!123", &random_hash));
        assert!(!verify_password("MySecret!123", "no-dash"));
        assert!(!verify_password("MySecret!123", "a-b-c"));
        assert!(!verify_password("MySecret!123", "zzzz-0001"));
        assert!(!verify_password("MySecret!123", "0001-zzzz"));
        assert!(!verify_password("MySecret!123", "0001-0001"));

        let wakeup = OutboxWakeupSignal::default();
        wakeup.pulse();
        wakeup.wait_or_timeout(Duration::from_millis(50)).await;
        wakeup.wait_or_timeout(Duration::from_millis(5)).await;

        let tracker = OutboxActivityTracker::default();
        assert!(!tracker.is_busy());
        tracker.enter_batch();
        assert!(tracker.is_busy());
        tracker.exit_batch();
        assert!(!tracker.is_busy());

        assert!(OtlpHttpExporter::start("svc".into(), "   ").is_none());
        let payload = build_otlp_json_payload(
            "ModularMonolith.Test",
            &[
                RecordedSpan {
                    trace_id: "0123456789abcdef0123456789abcdef".into(),
                    span_id: "0123456789abcdef".into(),
                    parent_span_id: Some("fedcba9876543210".into()),
                    name: "GET /health".into(),
                    kind: SpanKind::Server,
                    start_time_unix_nano: 100,
                    end_time_unix_nano: 200,
                    status_error: None,
                    attributes: vec![("k".into(), "v".into())],
                },
                RecordedSpan {
                    trace_id: "0123456789abcdef0123456789abcdef".into(),
                    span_id: "fedcba9876543210".into(),
                    parent_span_id: None,
                    name: "err".into(),
                    kind: SpanKind::Internal,
                    start_time_unix_nano: 100,
                    end_time_unix_nano: 200,
                    status_error: Some("boom".into()),
                    attributes: vec![],
                },
            ],
        );
        assert_eq!(
            payload["resourceSpans"][0]["scopeSpans"][0]["spans"]
                .as_array()
                .unwrap()
                .len(),
            2
        );
    }

    #[test]
    fn connection_string_parser_covers_error_and_ssl_mode_branches() {
        assert!(parse_pg_connect_options("   ").is_err());
        assert!(parse_pg_connect_options("postgres://:bad-port").is_err());
        assert!(parse_pg_connect_options("UnknownKey=abc;NoEquals").is_err());
        assert!(parse_pg_connect_options("Host=localhost;Port=abc").is_err());

        for ssl in [
            "disable",
            "prefer",
            "require",
            "verify-ca",
            "verify-full",
            "other",
        ] {
            let conn = format!(
                "Server=db.local;Initial Catalog=modular_monolith;User Id=u;Pwd=p;SSL Mode={ssl};;Ignored"
            );
            let opts = parse_pg_connect_options(&conn).expect("valid conn");
            assert_eq!(opts.get_host(), "db.local");
        }
    }
}
