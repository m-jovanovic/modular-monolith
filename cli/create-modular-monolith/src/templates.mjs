import { getOidcProviderDescriptor } from "./banner.mjs";

export function buildKeycloakRealmJson() {
  return `${JSON.stringify(
    {
      realm: "modular-monolith",
      displayName: "Modular Monolith",
      enabled: true,
      sslRequired: "none",
      registrationAllowed: true,
      loginWithEmailAllowed: true,
      duplicateEmailsAllowed: false,
      resetPasswordAllowed: true,
      editUsernameAllowed: false,
      accessTokenLifespan: 3600,
      clients: [
        {
          clientId: "modular-monolith-web",
          name: "Operations Console & Local CLI",
          enabled: true,
          protocol: "openid-connect",
          publicClient: true,
          standardFlowEnabled: true,
          implicitFlowEnabled: false,
          directAccessGrantsEnabled: false,
          serviceAccountsEnabled: false,
          fullScopeAllowed: true,
          rootUrl: "http://localhost:3000",
          baseUrl: "http://localhost:3000",
          redirectUris: [
            "http://localhost:3000/*",
            "http://127.0.0.1:3000/*",
            "http://localhost:5173/*",
            "http://127.0.0.1:5173/*",
          ],
          webOrigins: [
            "http://localhost:3000",
            "http://127.0.0.1:3000",
            "http://localhost:5173",
            "http://127.0.0.1:5173",
          ],
          attributes: {
            "pkce.code.challenge.method": "S256",
            "post.logout.redirect.uris": "+",
          },
          protocolMappers: [
            {
              name: "modular-monolith-api-audience",
              protocol: "openid-connect",
              protocolMapper: "oidc-audience-mapper",
              consentRequired: false,
              config: {
                "included.custom.audience": "modular-monolith-api",
                "id.token.claim": "false",
                "access.token.claim": "true",
                "lightweight.claim": "false",
              },
            },
          ],
        },
      ],
      users: [
        {
          username: "admin@example.com",
          email: "admin@example.com",
          firstName: "Elena",
          lastName: "Vance",
          enabled: true,
          emailVerified: true,
          credentials: [{ type: "password", value: "Demo!Admin123", temporary: false }],
        },
        {
          username: "catalog@example.com",
          email: "catalog@example.com",
          firstName: "Marcus",
          lastName: "Chen",
          enabled: true,
          emailVerified: true,
          credentials: [{ type: "password", value: "Demo!Catalog123", temporary: false }],
        },
        {
          username: "warehouse@example.com",
          email: "warehouse@example.com",
          firstName: "Sora",
          lastName: "Takahashi",
          enabled: true,
          emailVerified: true,
          credentials: [{ type: "password", value: "Demo!Warehouse123", temporary: false }],
        },
        {
          username: "buyer@example.com",
          email: "buyer@example.com",
          firstName: "Liam",
          lastName: "O'Connor",
          enabled: true,
          emailVerified: true,
          credentials: [{ type: "password", value: "Demo!Buyer123", temporary: false }],
        },
      ],
    },
    null,
    2,
  )}\n`;
}

/** The gateway's upstream variables: one per module, plus the shared system routes. */
function upstreamNames(mode) {
  const modules = mode === "skeleton" ? ["USERS"] : ["USERS", "CATALOG", "INVENTORY", "ORDERS", "SHIPMENTS"];
  return [...modules, "SYSTEM"].map((name) => `${name}_UPSTREAM`);
}

export function buildDockerCompose({
  projectName,
  runtime,
  mode = "reference",
  includeUi,
  authMode = "local-jwt",
  oidcProvider = null,
  eventBus = "in-memory",
}) {
  const safeSlug = projectName.toLowerCase().replace(/[^a-z0-9_-]+/g, "-").replace(/^-+|-+$/g, "") || "modular-monolith";
  const webContext = "./web";
  const useLocalKeycloak = authMode === "oidc" && (oidcProvider ?? "keycloak") === "keycloak";

  const keycloakBlock = useLocalKeycloak
    ? `
  keycloak:
    image: quay.io/keycloak/keycloak:26.8
    container_name: ${safeSlug}-keycloak
    restart: unless-stopped
    command: start-dev --import-realm
    environment:
      KC_BOOTSTRAP_ADMIN_USERNAME: \${KEYCLOAK_ADMIN:-admin}
      KC_BOOTSTRAP_ADMIN_PASSWORD: \${KEYCLOAK_ADMIN_PASSWORD:-admin}
      KC_HOSTNAME: http://localhost:\${KEYCLOAK_PORT:-8081}
      KC_HOSTNAME_BACKCHANNEL_DYNAMIC: "true"
      KC_HTTP_ENABLED: "true"
      KC_HEALTH_ENABLED: "true"
    volumes:
      - ./infra/keycloak:/opt/keycloak/data/import:ro
    ports:
      - "127.0.0.1:\${KEYCLOAK_PORT:-8081}:8080"
    healthcheck:
      test: ["CMD", "/bin/bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/9000 && printf 'GET /health/ready HTTP/1.1\\\\r\\\\nHost: localhost\\\\r\\\\nConnection: close\\\\r\\\\n\\\\r\\\\n' >&3 && grep -q '200 OK' <&3"]
      interval: 5s
      timeout: 3s
      retries: 25
`
    : "";

  const useRabbitMq = eventBus === "rabbitmq";
  const rabbitMqBlock = useRabbitMq
    ? `
  rabbitmq:
    image: rabbitmq:4.4-management-alpine
    container_name: ${safeSlug}-rabbitmq
    restart: unless-stopped
    ports:
      - "127.0.0.1:\${RABBITMQ_PORT:-5672}:5672"
      - "127.0.0.1:\${RABBITMQ_MANAGEMENT_PORT:-15672}:15672"
    healthcheck:
      test: ["CMD", "rabbitmq-diagnostics", "-q", "ping"]
      interval: 5s
      timeout: 5s
      retries: 20
`
    : "";
  const rabbitMqDependency = useRabbitMq
    ? `
      rabbitmq:
        condition: service_healthy`
    : "";

  const keycloakDependency = useLocalKeycloak
    ? `
      keycloak:
        condition: service_healthy`
    : "";

  const authEnvBlock = useLocalKeycloak
    ? `      Authentication__Mode: \${AUTH_MODE:-Oidc}
      Authentication__Oidc__Authority: \${AUTH_OIDC_AUTHORITY:-http://localhost:8081/realms/modular-monolith}
      Authentication__Oidc__Audience: \${AUTH_OIDC_AUDIENCE:-modular-monolith-api}
      Authentication__Oidc__MetadataAddress: \${AUTH_OIDC_METADATA_ADDRESS:-http://keycloak:8080/realms/modular-monolith/.well-known/openid-configuration}
      Authentication__Oidc__RequireHttpsMetadata: \${AUTH_OIDC_REQUIRE_HTTPS:-false}
      Authentication__Oidc__AutoProvisionUsers: \${AUTH_OIDC_AUTO_PROVISION_USERS:-true}`
    : `      Authentication__Mode: \${AUTH_MODE:-LocalJwt}
      Authentication__Oidc__Authority: \${AUTH_OIDC_AUTHORITY:-}
      Authentication__Oidc__Audience: \${AUTH_OIDC_AUDIENCE:-}
      Authentication__Oidc__MetadataAddress: \${AUTH_OIDC_METADATA_ADDRESS:-}
      Authentication__Oidc__RequireHttpsMetadata: \${AUTH_OIDC_REQUIRE_HTTPS:-true}
      Authentication__Oidc__AutoProvisionUsers: \${AUTH_OIDC_AUTO_PROVISION_USERS:-true}`;

  const webBlock = includeUi
    ? `
  web:
    build:
      context: ${webContext}
      dockerfile: Dockerfile
      args:
        VITE_OIDC_CLIENT_ID: \${OIDC_CLIENT_ID:-modular-monolith-web}
        VITE_OIDC_SCOPE: \${OIDC_SCOPE:-openid profile email}
        VITE_OIDC_RESOURCE: \${OIDC_RESOURCE:-}
    container_name: ${safeSlug}-web
    restart: unless-stopped
    depends_on:
      gateway:
        condition: service_healthy
    ports:
      - "127.0.0.1:\${WEB_PORT:-3000}:80"
`
    : "";

  return `name: ${safeSlug}

services:
  postgres:
    image: postgres:18-alpine
    container_name: ${safeSlug}-postgres
    restart: unless-stopped
    environment:
      POSTGRES_DB: \${POSTGRES_DB:-modular_monolith}
      POSTGRES_USER: \${POSTGRES_USER:-modular_monolith}
      POSTGRES_PASSWORD: \${POSTGRES_PASSWORD:-modular_monolith_dev_password}
    ports:
      - "127.0.0.1:\${POSTGRES_PORT:-5432}:5432"
    volumes:
      - ${safeSlug}-postgres-data:/var/lib/postgresql
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U \${POSTGRES_USER:-modular_monolith} -d \${POSTGRES_DB:-modular_monolith}"]
      interval: 3s
      timeout: 3s
      retries: 20

  otel-lgtm:
    image: grafana/otel-lgtm:latest
    container_name: ${safeSlug}-telemetry
    restart: unless-stopped
    environment:
      GF_AUTH_ANONYMOUS_ENABLED: "true"
      GF_AUTH_ANONYMOUS_ORG_ROLE: "Viewer"
      GF_AUTH_DISABLE_LOGIN_FORM: "false"
    ports:
      - "127.0.0.1:\${GRAFANA_PORT:-3001}:3000"
      - "127.0.0.1:\${OTEL_GRPC_PORT:-4317}:4317"
      - "127.0.0.1:\${OTEL_HTTP_PORT:-4318}:4318"
${keycloakBlock}${rabbitMqBlock}
  api:
    build:
      context: .
      dockerfile: Dockerfile
    container_name: ${safeSlug}-api
    restart: unless-stopped
    depends_on:
      postgres:
        condition: service_healthy
      otel-lgtm:
        condition: service_started${keycloakDependency}${rabbitMqDependency}
    environment:
      ASPNETCORE_ENVIRONMENT: \${ASPNETCORE_ENVIRONMENT:-Production}
      ASPNETCORE_HTTP_PORTS: "8080"
      PORT: "8080"
      DATABASE_URL: "postgres://\${POSTGRES_USER:-modular_monolith}:\${POSTGRES_PASSWORD:-modular_monolith_dev_password}@postgres:5432/\${POSTGRES_DB:-modular_monolith}"
      ConnectionStrings__Database: "Host=postgres;Port=5432;Database=\${POSTGRES_DB:-modular_monolith};Username=\${POSTGRES_USER:-modular_monolith};Password=\${POSTGRES_PASSWORD:-modular_monolith_dev_password};Include Error Detail=true"
      Database__ApplyMigrationsOnStartup: \${DATABASE_APPLY_MIGRATIONS:-true}
      Database__SeedDemoData: \${DATABASE_SEED_DEMO_DATA:-false}
      FirstAdmin__Email: \${FIRST_ADMIN_EMAIL:-}
      FirstAdmin__Password: \${FIRST_ADMIN_PASSWORD:-}
      FirstAdmin__OidcSubject: \${FIRST_ADMIN_OIDC_SUBJECT:-}
${authEnvBlock}
      Jwt__Issuer: \${JWT_ISSUER:-modular-monolith-api}
      Jwt__Audience: \${JWT_AUDIENCE:-modular-monolith-web}
      Jwt__SecretKey: \${JWT_SECRET_KEY:-modular-monolith-local-development-jwt-signing-key-do-not-use-in-production-64b!}
      Jwt__ExpirationInMinutes: \${JWT_EXPIRATION_MINUTES:-60}
      # Proxies whose X-Forwarded-For is believed when keying the login rate limit (nginx and Traefik on the compose network).
      ForwardedHeaders__TrustedProxies: \${FORWARDED_TRUSTED_PROXIES:-10.0.0.0/8,172.16.0.0/12,192.168.0.0/16}
      EventBus__Transport: \${EVENTBUS_TRANSPORT:-${useRabbitMq ? "RabbitMq" : "InMemory"}}
      EventBus__RabbitMq__ConnectionString: \${EVENTBUS_RABBITMQ_CONNECTION_STRING:-amqp://guest:guest@rabbitmq:5672/}
      EventBus__ChannelCapacity: \${EVENTBUS_CHANNEL_CAPACITY:-1024}
      EventBus__MaxDeliveryAttempts: \${EVENTBUS_MAX_DELIVERY_ATTEMPTS:-3}
      EventBus__InitialRetryDelayMs: \${EVENTBUS_INITIAL_RETRY_DELAY_MS:-75}
      EventBus__ConsumerConcurrency: \${EVENTBUS_CONSUMER_CONCURRENCY:-4}
      Outbox__Workers: \${OUTBOX_WORKERS:-4}
      Cors__AllowedOrigins__0: "http://localhost:\${WEB_PORT:-3000}"
      Cors__AllowedOrigins__1: "http://127.0.0.1:\${WEB_PORT:-3000}"
      Cors__AllowedOrigins__2: "http://localhost:5173"
      OTEL_EXPORTER_OTLP_ENDPOINT: "http://otel-lgtm:4317"
      OTEL_EXPORTER_OTLP_HTTP_ENDPOINT: "http://otel-lgtm:4318"
      OTEL_EXPORTER_OTLP_PROTOCOL: "grpc"
      OTEL_SERVICE_NAME: "${projectName}.Api"
    expose:
      - "8080"

  gateway:
    image: traefik:v3.8
    container_name: ${safeSlug}-gateway
    restart: unless-stopped
    depends_on:
      api:
        condition: service_started
      otel-lgtm:
        condition: service_started
    environment:
${upstreamNames(mode).map((name) => `      ${name}: \${${name}:-http://api:8080}`).join("\n")}
    volumes:
      - ./infra/gateway/traefik.yml:/etc/traefik/traefik.yml:ro
      - ./infra/gateway/dynamic:/etc/traefik/dynamic:ro
    ports:
      - "127.0.0.1:\${API_PORT:-5000}:8080"
    healthcheck:
      test: ["CMD", "traefik", "healthcheck", "--ping"]
      interval: 5s
      timeout: 3s
      retries: 10
${webBlock}
volumes:
  ${safeSlug}-postgres-data:
`;
}

export function buildEnvExample({ projectName, mode, authMode, oidcProvider = null, includeUi, eventBus = "in-memory" }) {
  const isOidc = authMode === "oidc";
  const provider = isOidc ? getOidcProviderDescriptor(oidcProvider ?? "keycloak") : null;
  const isLocalKeycloak = Boolean(provider?.localDocker);

  const authBlock = isLocalKeycloak
    ? `# --- Authentication (Local Keycloak OIDC in Docker + In-App RBAC) ---
# Keycloak boots automatically at http://localhost:8081 with the pre-imported 'modular-monolith' realm.
AUTH_MODE=Oidc
AUTH_OIDC_AUTHORITY=${provider.authority}
AUTH_OIDC_AUDIENCE=${provider.audience}
AUTH_OIDC_REQUIRE_HTTPS=false
AUTH_OIDC_AUTO_PROVISION_USERS=true
# Leave blank when running the API on localhost; docker-compose.yml defaults it to http://keycloak:8080/...
AUTH_OIDC_METADATA_ADDRESS=

# Local Keycloak container settings (Admin Console: http://localhost:8081)
KEYCLOAK_PORT=8081
KEYCLOAK_ADMIN=admin
KEYCLOAK_ADMIN_PASSWORD=admin`
    : isOidc && provider
      ? `# --- Authentication (Manual OIDC Setup: ${provider.shortLabel} + In-App RBAC) ---
# Replace the placeholder values below with your ${provider.shortLabel} tenant details.
# Full recipes for Clerk, Auth0, Entra ID, Cognito, WorkOS, Supabase, Zitadel, and Keycloak:
#   docs/external-identity-providers.md
AUTH_MODE=Oidc
AUTH_OIDC_AUTHORITY=${provider.authority}
AUTH_OIDC_AUDIENCE=${provider.audience}
AUTH_OIDC_REQUIRE_HTTPS=true
AUTH_OIDC_AUTO_PROVISION_USERS=true
AUTH_OIDC_METADATA_ADDRESS=`
      : `# --- Authentication ("LocalJwt" or "Oidc" for Keycloak, Clerk, Auth0, Entra ID, Cognito, WorkOS, Supabase, Zitadel) ---
AUTH_MODE=LocalJwt
AUTH_OIDC_AUTHORITY=
AUTH_OIDC_AUDIENCE=
AUTH_OIDC_REQUIRE_HTTPS=true
AUTH_OIDC_AUTO_PROVISION_USERS=true
AUTH_OIDC_METADATA_ADDRESS=`;

  return `# ==============================================================================
# ${projectName} — Modular Monolith Environment (.env.example)
# Copy to \`.env\` before booting: cp .env.example .env
# ==============================================================================

# --- PostgreSQL 18 (Strict Schema-per-Module · 0 tables in public) ---
POSTGRES_DB=modular_monolith
POSTGRES_USER=modular_monolith
POSTGRES_PASSWORD=change-me-local-postgres-password
POSTGRES_PORT=5432

# --- API Host & Traefik v3 Strangler-Fig Edge Gateway ---
ASPNETCORE_ENVIRONMENT=Development
API_PORT=5000
DATABASE_APPLY_MIGRATIONS=true
DATABASE_SEED_DEMO_DATA=false

# Where Traefik v3 sends each module's routes. Changing one is the last step of moving a module out:
# read docs/service-extraction-gateway.md first.
${upstreamNames(mode).map((name) => `${name}=http://api:8080`).join("\n")}

# Your first administrator. Read at startup, and ignored once an active user has the Admin role.
# LocalJwt: an email and a password of at least 8 characters. Put the password in single quotes if it has a $ or a #.
FIRST_ADMIN_EMAIL=
FIRST_ADMIN_PASSWORD=
# Oidc: the administrator's "sub" claim at the identity provider.
FIRST_ADMIN_OIDC_SUBJECT=

${authBlock}
${
  includeUi
    ? `
# OIDC client of the web console, compiled into the web image. OIDC_RESOURCE is for providers that need a resource indicator.
OIDC_CLIENT_ID=modular-monolith-web
OIDC_SCOPE=openid profile email
OIDC_RESOURCE=
`
    : ""
}
# --- Local JWT Settings (used when AUTH_MODE=LocalJwt; HS512 requires >= 64 UTF-8 bytes) ---
JWT_ISSUER=modular-monolith-api
JWT_AUDIENCE=modular-monolith-web
JWT_SECRET_KEY=replace-with-at-least-64-byte-cryptographically-random-signing-secret-key!
JWT_EXPIRATION_MINUTES=60

# Proxies (IPs or CIDRs, comma-separated) allowed to set X-Forwarded-For. Loopback is always trusted.
# Narrow this to your real load balancer addresses in production.
FORWARDED_TRUSTED_PROXIES=10.0.0.0/8,172.16.0.0/12,192.168.0.0/16

# --- Event Bus: InMemory (bounded channels in the process) or RabbitMq (durable broker) ---
EVENTBUS_TRANSPORT=${eventBus === "rabbitmq" ? "RabbitMq" : "InMemory"}
EVENTBUS_RABBITMQ_CONNECTION_STRING=amqp://guest:guest@rabbitmq:5672/
EVENTBUS_CHANNEL_CAPACITY=1024
EVENTBUS_MAX_DELIVERY_ATTEMPTS=3
EVENTBUS_INITIAL_RETRY_DELAY_MS=75
# Concurrent deliveries per subscription and outbox workers per module; 1 and 1 keep strict event order.
EVENTBUS_CONSUMER_CONCURRENCY=4
OUTBOX_WORKERS=4
${
  includeUi
    ? `
# --- React 19 + TailwindCSS v4 Operations UI ---
WEB_PORT=3000
`
    : ""
}
# --- Grafana OpenTelemetry Stack (\`grafana/otel-lgtm\`: Tempo, Loki, Prometheus + MCP) ---
GRAFANA_PORT=3001
OTEL_GRPC_PORT=4317
OTEL_HTTP_PORT=4318
`;
}

export function buildSkeletonTraefikRoutes() {
  return `# ==============================================================================
# Edge Gateway — Dynamic Per-Module Strangler-Fig Routing Table (Skeleton Mode)
# Add a dedicated router + service whenever you scaffold a new Bounded Context.
# ==============================================================================

http:
  routers:
    users-router:
      entryPoints: [web]
      rule: "Path(\`/api/users\`) || PathPrefix(\`/api/users/\`)"
      priority: 100
      middlewares: [users-header]
      service: users-service

    # Example when adding a new Billing module:
    # billing-router:
    #   entryPoints: [web]
    #   rule: "Path(\`/api/billing\`) || PathPrefix(\`/api/billing/\`)"
    #   priority: 100
    #   service: billing-service

    system-router:
      entryPoints: [web]
      rule: "PathPrefix(\`/\`)"
      priority: 1
      middlewares: [system-header]
      service: system-service

  middlewares:
    users-header:
      headers:
        customResponseHeaders:
          X-ModularMonolith-Module: "Users"
    system-header:
      headers:
        customResponseHeaders:
          X-ModularMonolith-Module: "System"

  services:
    users-service:
      loadBalancer:
        servers:
          - url: '{{ or (env "USERS_UPSTREAM") "http://api:8080" }}'
    system-service:
      loadBalancer:
        servers:
          - url: '{{ or (env "SYSTEM_UPSTREAM") "http://api:8080" }}'
`;
}

export function buildCiWorkflow({ runtime, includeUi, eventBus = "in-memory" }) {
  const webDir = "web";
  // Every gate runs the full suite: the job's PostgreSQL 18 service backs the integration tests
  // (APP_TEST_DATABASE_URL; .NET starts its own with Testcontainers), and the RabbitMQ service runs
  // them over the broker when the project uses it.
  const verify = runtime === "dotnet" ? "./verify.sh --skip-web" : "./verify.sh";
  const setupStepsByRuntime = {
    dotnet: `      - uses: actions/setup-dotnet@v6
        with:
          global-json-file: global.json`,
    rust: `      - uses: Swatinem/rust-cache@v2`,
    go: `      - uses: actions/setup-go@v7
        with:
          go-version-file: go.mod
          cache-dependency-path: go.sum`,
    typescript: `      - uses: actions/setup-node@v7
        with:
          node-version: "26"
          cache: "npm"
          cache-dependency-path: package-lock.json
      - run: npm ci`,
    python: `      - uses: actions/setup-python@v7
        with:
          python-version: "3.15"`,
    java: `      - uses: actions/setup-java@v6
        with:
          distribution: "temurin"
          java-version: "27"
          cache: "maven"`,
    kotlin: `      - uses: actions/setup-java@v6
        with:
          distribution: "temurin"
          java-version: "27"
      - uses: gradle/actions/setup-gradle@v6
        with:
          gradle-version: "9.8.1"`,
  };
  const useRabbitMq = eventBus === "rabbitmq";
  const rabbitMqService = useRabbitMq
    ? `
      rabbitmq:
        image: rabbitmq:4.4-alpine
        ports: ["5672:5672"]
        options: >-
          --health-cmd "rabbitmq-diagnostics -q ping"
          --health-interval 5s --health-timeout 5s --health-retries 20`
    : "";
  const rabbitMqEnv = useRabbitMq
    ? `
      APP_TEST_EVENT_BUS: rabbitmq
      APP_TEST_RABBITMQ_URL: amqp://guest:guest@localhost:5672/`
    : "";
  const verifyJob = `    services:
      postgres:
        image: postgres:18-alpine
        env:
          POSTGRES_USER: modular_monolith
          POSTGRES_PASSWORD: modular_monolith_ci
          POSTGRES_DB: modular_monolith_test
        ports: ["5432:5432"]
        options: >-
          --health-cmd "pg_isready -U modular_monolith -d modular_monolith_test"
          --health-interval 3s --health-timeout 3s --health-retries 20${rabbitMqService}
    env:
      APP_TEST_DATABASE_URL: postgres://modular_monolith:modular_monolith_ci@localhost:5432/modular_monolith_test${rabbitMqEnv}
    steps:
      - uses: actions/checkout@v7
${setupStepsByRuntime[runtime]}
      - name: Build, guardrails, unit and integration tests
        run: chmod +x ./verify.sh && ${verify}`;

  const webJob = includeUi
    ? `
  verify-web:
    name: Verify React 19 UI & Traefik Gateway
    runs-on: ubuntu-latest
    timeout-minutes: 8
    steps:
      - uses: actions/checkout@v7
      - uses: actions/setup-node@v7
        with:
          node-version: "26"
          cache: "npm"
          cache-dependency-path: ${webDir}/package-lock.json
      - name: Build Production Web Bundle
        run: |
          npm --prefix ${webDir} ci
          npm --prefix ${webDir} run build
`
    : "";

  return `name: CI

on:
  push:
    branches: [main]
    paths-ignore:
      - "docs/**"
      - "**/*.md"
      - ".agents/**"
      - ".claude/**"
  pull_request:
    paths-ignore:
      - "docs/**"
      - "**/*.md"
      - ".agents/**"
      - ".claude/**"
  workflow_dispatch:

concurrency:
  group: \${{ github.workflow }}-\${{ github.ref }}
  cancel-in-progress: true

permissions:
  contents: read

jobs:
  verify-monolith:
    name: Verify Modular Monolith (${runtime})
    runs-on: ubuntu-latest
    timeout-minutes: 20
${verifyJob}
${webJob}`;
}

export const AGENT_SKILLS = ["domain-adaptation", "scaffold-module", "observe-telemetry"];

const MODULE_LAYOUT = {
  dotnet: { modules: "src/Api/Modules/<Module>/" },
  rust: {
    modules: "crates/modules/src/<module>/",
    schema: "crates/modules/src/<module>/database/schema.sql",
    migration: "`crates/modules/src/<module>/database/0002_<name>.sql`, plus a line for it in `MIGRATIONS` in `migrations.rs` next to it.",
  },
  go: {
    modules: "internal/modules/<module>/",
    schema: "internal/modules/<module>/database/schema.sql",
    migration: "`internal/modules/<module>/database/0002_<name>.sql`.",
  },
  typescript: {
    modules: "src/modules/<module>/",
    schema: "src/modules/<module>/database/schema-sql.ts",
    migration: "an entry `{ id: \"0002_<name>\", sql }` in `MIGRATIONS` in `src/modules/<module>/database/migrations.ts`.",
  },
  python: {
    modules: "modular_monolith/modules/<module>/",
    schema: "modular_monolith/modules/<module>/database/schema.sql",
    migration: "`modular_monolith/modules/<module>/database/0002_<name>.sql`.",
  },
  java: {
    modules: "src/main/java/io/modularmonolith/modules/<module>/",
    schema: "src/main/resources/db/<module>.sql",
    migration: "`src/main/resources/db/<module>/0002_<name>.sql`.",
  },
  kotlin: {
    modules: "src/main/kotlin/io/modularmonolith/modules/<module>/",
    schema: "src/main/resources/db/<module>.sql",
    migration: "`src/main/resources/db/<module>/0002_<name>.sql`.",
  },
};

export function buildAgentsMd({ projectName, runtimeDescriptor, mode, includeUi }) {
  const layout = MODULE_LAYOUT[runtimeDescriptor.id];
  const modules =
    mode === "skeleton"
      ? "It starts with one module, `users` (accounts, roles, permissions). Describe your own in `DOMAIN_BRIEF.md`, then use the `domain-adaptation` skill."
      : "It starts with a sample shop: `users`, `catalog`, `inventory`, `orders` and `shipments`. The `domain-adaptation` skill replaces it with your own domain.";
  const example =
    mode === "skeleton" ? "" : " The handlers that reserve stock for an order and create its shipment show how.";
  const schemaChanges = layout.schema
    ? `Each module starts from one SQL file, \`${layout.schema}\`. The app runs it once per database and refuses to start when a file it already applied has changed, so don't edit it after that. Put each later change in a new migration: ${layout.migration} Number them from \`0002\` without gaps. The app applies new ones at startup, each in its own transaction, so leave out \`BEGIN\` and \`COMMIT\`.`
    : `Each module has its own EF Core migrations, which the app applies at startup. Change the entities or their configuration, then add one:

\`\`\`sh
dotnet tool restore && dotnet restore
dotnet ef migrations add <Name> --project src/Api/ModularMonolith.Api.csproj --context <Module>DbContext \\
  --output-dir Modules/<Module>/Database/Migrations --namespace ModularMonolith.Modules.<Module>.Database.Migrations
\`\`\``;

  return `# ${projectName}

A modular monolith in ${runtimeDescriptor.label} with PostgreSQL 18: one deployable, split into modules in \`${layout.modules}\`. ${modules}

## Commands

\`\`\`sh
./verify.sh --fast               # build, lint, architecture and SQL rules, unit tests (verify.ps1 -Fast on Windows)
./verify.sh                      # adds integration tests (Docker)
docker compose up -d --build     # the whole stack; copy .env.example to .env first
\`\`\`

## Rules

The architecture tests enforce these, and their failure messages name the fix. Never weaken a test to get a change through.

- A module uses another module only through its \`contracts\`. The host uses only a module's root and \`contracts\`.
- A module's SQL names its own schema on every table (\`users.users\`) and never touches another module's schema or \`public\`.

Tests can't fully check these:

- **Data from another module**: keep a local copy, updated by that module's events. Call another module's public API in \`contracts\` only when a request must validate or snapshot something right now, and never to change its state. For a report that needs facts from several modules, follow \`docs/cross-module-reports.md\`.
- **Event handlers**: events arrive more than once, at the same time, and out of order. Lock the aggregate's row, check its state, and give the right result when a later event comes first.${example}
- **Publishing**: raise a domain event on the aggregate. It is written to the module's outbox in the same transaction as the change. Don't publish to the bus from a command handler.
- **Locking**: load what you change with \`SELECT ... FOR UPDATE\`. Lock several rows in one sorted statement (\`ORDER BY id FOR UPDATE\`), or concurrent requests deadlock.
- **Errors**: return a \`Result\` for an expected failure (it becomes RFC 9457 \`ProblemDetails\`). Exceptions are for infrastructure faults.
- **Simplicity**: one file per use case, concrete classes, no interface with a single implementation. \`contracts\` is the exception.

## Schema changes

${schemaChanges}

## Skills

\`.agents/skills/\` has a playbook for each multi-step job: ${AGENT_SKILLS.map((skill) => `\`${skill}\``).join(", ")}. For anything else, copy the nearest existing use case.${
    includeUi ? "\n\nThe React console is in `web/` and has its own `AGENTS.md`." : ""
  }
`;
}

export function buildDomainBriefMd({ projectName, runtimeDescriptor }) {
  return `# ${projectName} — Target Domain Specification (\`DOMAIN_BRIEF.md\`)

Fill out the sections below (or ask your AI coding agent to interview you!), then run in **Claude Code, Cursor, Codex, Windsurf, OpenCode, or Antigravity**:

> **Agent Prompt**: *"Read \`AGENTS.md\`, \`.agents/skills/domain-adaptation/SKILL.md\`, and \`DOMAIN_BRIEF.md\`, then scaffold our Bounded Contexts in ${runtimeDescriptor.label}, wire the PostgreSQL schemas and Traefik routes, and verify all architecture guardrails pass."*

---

## 1. Product Vision
- **Product Name**: ${projectName}
- **Core Problem Solved**: *(Describe your product in 2–3 sentences)*

## 2. Bounded Contexts & PostgreSQL 18 Schemas (Aim for 3–6 Cohesive Modules)

| Module Name (PascalCase) | PostgreSQL Schema (\`snake_case\`) | Core Aggregates & Invariants | Key Commands & Queries |
| :--- | :--- | :--- | :--- |
| **Users** *(Included)* | \`users\` | \`User\`, \`Role\`, \`Permission\` (RBAC) | Register, Login / OIDC JIT, AssignRole |
| **Example: Billing** | \`billing\` | \`Subscription\`, \`Invoice\` | CreateSubscription, RecordPayment |
| **Example: Workspaces** | \`workspaces\` | \`Workspace\`, \`Member\` | ProvisionWorkspace, InviteMember |

## 3. Asynchronous Cross-Module Workflows (Outbox -> \`${runtimeDescriptor.channel}\` -> Inbox)
- \`UserRegistered\` (\`users\`) -> provisions default member profile in \`workspaces\`.
- *(List your domain events and which downstream modules subscribe to them)*

## 4. Roles & Permissions (In-App RBAC)
- \`Admin\`: Full platform access
- \`Member\`: Standard tenant access
`;
}

export function buildProjectReadme({
  projectName,
  runtimeDescriptor,
  mode,
  includeUi,
  authMode = "local-jwt",
  oidcProvider = null,
  eventBus = "in-memory",
}) {
  const provider = authMode === "oidc" ? getOidcProviderDescriptor(oidcProvider ?? "keycloak") : null;
  const isLocalKeycloak = Boolean(provider?.localDocker);
  const useRabbitMq = eventBus === "rabbitmq";
  const eventBusBullet = useRabbitMq
    ? "- **RabbitMQ Event Bus** (durable topic exchange, one queue + dead-letter queue per subscription) behind the same `IEventBus` seam as the in-memory bus, fed by a `FOR UPDATE SKIP LOCKED` transactional outbox and an idempotent inbox"
    : `- **In-Process Bounded-Channel Topic Pub/Sub** (\`${runtimeDescriptor.channel}\`) + Transactional Outbox (\`FOR UPDATE SKIP LOCKED\`) & Idempotent Inbox. To move to a broker, add a RabbitMQ service and set \`EVENTBUS_TRANSPORT=RabbitMq\` (every runtime ships the RabbitMQ bus)`;
  const rabbitMqEndpointLine = useRabbitMq ? "- **RabbitMQ Management UI**: `http://localhost:15672` (`guest` / `guest`)\n" : "";
  const keycloakEndpointLine = isLocalKeycloak
    ? "- **Keycloak OIDC Identity Provider**: `http://localhost:8081` (Admin Console: `admin` / `admin`, Realm: `modular-monolith`, Client: `modular-monolith-web`)\n"
    : "";
  const authSection = isLocalKeycloak
    ? `
## Local OIDC Authentication (Keycloak)

This local Compose profile imports the [development realm](./infra/keycloak/modular-monolith-realm.json) with four sample identities. Open the console and select **Sign In** to authenticate through Keycloak with authorization code and PKCE. Each newly provisioned account starts as a Customer. Your first administrator gives the others their roles.

- \`admin@example.com\` / \`Demo!Admin123\`
- \`catalog@example.com\` / \`Demo!Catalog123\`
- \`warehouse@example.com\` / \`Demo!Warehouse123\`
- \`buyer@example.com\` / \`Demo!Buyer123\`
`
    : provider
      ? `
## Manual OIDC Setup (${provider.shortLabel})

Update \`AUTH_OIDC_AUTHORITY\` and \`AUTH_OIDC_AUDIENCE\` in \`.env\` with your **${provider.shortLabel}** tenant credentials before booting. See [\`docs/external-identity-providers.md\`](./docs/external-identity-providers.md) for provider recipes and claim mapping options.
`
      : "";
  const firstAdministrator = provider
    ? `
## Your First Administrator

A new project has no administrator, and everyone who signs in starts as a Customer. Set \`FIRST_ADMIN_OIDC_SUBJECT\` in \`.env\` to your own \`sub\` claim${isLocalKeycloak ? " (in Keycloak, the ID on the user's page in the admin console)" : ""}, run \`docker compose up -d\` and sign in. You are then the administrator and give the others their roles.
`
    : `
## Your First Administrator

A new project has no users. Set \`FIRST_ADMIN_EMAIL\` and \`FIRST_ADMIN_PASSWORD\` in \`.env\` before you start it, and the API creates that administrator. Everyone who registers starts as a Customer, and the administrator gives them their roles. If the account is missing, look for "first administrator" in \`docker compose logs api\`.
`;

  const receivingQuickstart = mode === "reference" && includeUi ? `
### Receive a supplier delivery

In a seeded workspace, open your account at the bottom of the sidebar and switch to **Warehouse Operator** under **Sample accounts**. From **Inventory**, open a SKU and choose **Order stock**. Order 10 units from a supplier, then open the order under **Purchase orders** and record a delivery of 4 units with its packing slip reference. The stock ledger gains 4 units and the order shows 6 outstanding. Receive the balance later or cancel the outstanding units.
` : "";

  return `<p align="center">
  <img src="./docs/assets/banner.svg" alt="${projectName} — Modular Monolith Software Factory" width="100%" />
</p>

# ${projectName}

Production-grade **Modular Monolith** in **${runtimeDescriptor.label}** (\`${runtimeDescriptor.stack}\`), scaffolded with [\`create-modular-monolith\`](https://modularmonolith.com).

- **Strict Bounded Context Isolation** enforced on every build via \`${runtimeDescriptor.guardrail}\`
- **PostgreSQL 18 Schema-per-Module** (\`0\` tables in \`public\`, static SQL \`<schema>.<table>\` scanner)
${eventBusBullet}
- **Traefik v3 Strangler-Fig Edge Gateway** (\`infra/gateway/\` on \`:5000\` — one route per module, so client URLs stay the same if a module later moves into its own service: [what that takes](docs/service-extraction-gateway.md))
- **Grafana OpenTelemetry Stack (\`grafana/otel-lgtm\`)** on \`http://localhost:3001\` (Tempo distributed traces, Loki logs, Prometheus metrics) + pre-wired **Grafana MCP (\`.mcp.json\`)**
- **Universal AI Agent Support** out of the box (\`AGENTS.md\`, \`CLAUDE.md\`, \`.mcp.json\`, and \`.agents/skills/\`)

## Quickstart

\`\`\`sh
# 1. Verify compiler, architecture & SQL schema guardrails, and unit tests
./verify.sh          # Windows PowerShell: ./verify.ps1

# 2. Boot PostgreSQL 18 + Monolith + Traefik v3 + Grafana OpenTelemetry${useRabbitMq ? " + RabbitMQ" : ""}${isLocalKeycloak ? " + Keycloak OIDC" : ""}${includeUi ? " + React 19 UI" : ""}
cp .env.example .env
docker compose up -d --build
\`\`\`

### Local Endpoints
${includeUi ? "- **Operations Console (React 19)**: `http://localhost:3000`\n" : ""}- **Traefik v3 Edge Gateway & API**: \`http://localhost:5000\` (\`/health\`, \`/ready\`, \`/openapi/v1.json\`, \`/api/system/architecture\`)
${keycloakEndpointLine}${rabbitMqEndpointLine}- **Grafana OpenTelemetry UI (Tempo / Loki / Prometheus)**: \`http://localhost:3001\`
${authSection}${firstAdministrator}${receivingQuickstart}${
    mode === "skeleton"
      ? `
## Next Step: Adapt to Your Business Domain

1. Describe your target modules and workflows in [\`DOMAIN_BRIEF.md\`](./DOMAIN_BRIEF.md).
2. Open **any AI coding agent** (Claude Code, Cursor, Codex, Antigravity, Windsurf, OpenCode) in this directory and prompt:
   > *"Adapt this modular monolith to \`DOMAIN_BRIEF.md\` following \`.agents/skills/domain-adaptation/SKILL.md\` and verify all guardrails pass."*
`
      : `
## Re-Targeting to Your Own Domain

Open **any AI coding agent** in this folder and prompt:
> *"Use \`.agents/skills/domain-adaptation/SKILL.md\` to replace the sample commerce modules with <your domain> and verify all architecture guardrails pass."*
`
  }
`;
}

export function buildDotnetRootVerifyPs1({ includeUi }) {
  return `#!/usr/bin/env pwsh
param(
    [switch]$Fast,
    [switch]$SkipWeb
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
Push-Location $Root

try {
    Write-Host "==> [.NET 11] Building solution (TreatWarningsAsErrors + SonarAnalyzer)..." -ForegroundColor Cyan
    dotnet build ModularMonolith.slnx -c Release --nologo /warnaserror
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    Write-Host "==> [.NET 11] Running Architecture & Schema-per-Module Guardrails..." -ForegroundColor Cyan
    dotnet test tests/ModularMonolith.ArchitectureTests/ModularMonolith.ArchitectureTests.csproj -c Release --no-build --nologo
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    Write-Host "==> [.NET 11] Running Domain & EventBus Unit Tests..." -ForegroundColor Cyan
    dotnet test tests/ModularMonolith.UnitTests/ModularMonolith.UnitTests.csproj -c Release --no-build --nologo
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    if ((-not $Fast) -and (Test-Path "tests/ModularMonolith.IntegrationTests/ModularMonolith.IntegrationTests.csproj")) {
        Write-Host "==> [.NET 11] Running Testcontainers PostgreSQL Integration Tests..." -ForegroundColor Cyan
        dotnet test tests/ModularMonolith.IntegrationTests/ModularMonolith.IntegrationTests.csproj -c Release --no-build --nologo
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
${
  includeUi
    ? `
    if ((-not $SkipWeb) -and (Test-Path "web/package.json")) {
        Write-Host "==> [Web] Building React 19 Operations UI..." -ForegroundColor Cyan
        if (-not (Test-Path "web/node_modules")) {
            npm --prefix web ci
            if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        }
        npm --prefix web run build
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
`
    : ""
}
    Write-Host "==> ALL VERIFICATION GATES PASSED." -ForegroundColor Green
}
finally {
    Pop-Location
}
`;
}

export function buildDotnetRootVerifySh({ includeUi }) {
  return `#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "\${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT_DIR"

FAST="false"
SKIP_WEB="false"
for arg in "$@"; do
  case "$arg" in
    --fast|-Fast) FAST="true" ;;
    --skip-web|-SkipWeb) SKIP_WEB="true" ;;
  esac
done

echo "==> [.NET 11] Building solution (TreatWarningsAsErrors + SonarAnalyzer)..."
dotnet build ModularMonolith.slnx -c Release --nologo /warnaserror

echo "==> [.NET 11] Running Architecture & Schema-per-Module Guardrails..."
dotnet test tests/ModularMonolith.ArchitectureTests/ModularMonolith.ArchitectureTests.csproj -c Release --no-build --nologo

echo "==> [.NET 11] Running Domain & EventBus Unit Tests..."
dotnet test tests/ModularMonolith.UnitTests/ModularMonolith.UnitTests.csproj -c Release --no-build --nologo

if [[ "$FAST" != "true" && -f "tests/ModularMonolith.IntegrationTests/ModularMonolith.IntegrationTests.csproj" ]]; then
  echo "==> [.NET 11] Running Testcontainers PostgreSQL Integration Tests..."
  dotnet test tests/ModularMonolith.IntegrationTests/ModularMonolith.IntegrationTests.csproj -c Release --no-build --nologo
fi
${
  includeUi
    ? `
if [[ "$SKIP_WEB" != "true" && -f "web/package.json" ]]; then
  echo "==> [Web] Building React 19 Operations UI..."
  [[ -d "web/node_modules" ]] || npm --prefix web ci
  npm --prefix web run build
fi
`
    : ""
}
echo "==> ALL VERIFICATION GATES PASSED."
`;
}
