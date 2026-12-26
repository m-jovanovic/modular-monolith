package common

import (
	"fmt"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"
)

// Config holds all runtime configuration loaded from environment variables.
type Config struct {
	Port                     string
	DatabaseURL              string
	ApplyMigrationsOnStartup bool
	SeedDemoData             bool

	// The first administrator, created or promoted only while no active user has the Admin role.
	FirstAdminEmail       string
	FirstAdminPassword    string
	FirstAdminOidcSubject string

	AuthMode                 string
	OidcAuthority            string
	OidcAudience             string
	OidcMetadataAddress      string
	OidcRequireHttpsMetadata bool
	OidcAutoProvisionUsers   bool

	JwtIssuer              string
	JwtAudience            string
	JwtSecretKey           string
	JwtExpirationInMinutes int

	EventBusChannelCapacity     int
	EventBusMaxDeliveryAttempts int
	EventBusInitialRetryDelayMs int
	// EventBusConsumerConcurrency is how many deliveries of one subscription are handled at the same time.
	EventBusConsumerConcurrency int
	EventBusTransport           string
	RabbitMQURL                 string
	RabbitMQExchange            string

	OutboxMaxAttempts       int
	OutboxRetryDelaySeconds int
	OutboxRetentionDays     int
	// OutboxWorkers is the number of outbox workers per module (see outbox.EffectiveWorkers).
	OutboxWorkers int

	// TrustedProxies lists the proxies (IPs or CIDRs) whose X-Forwarded-For is believed.
	TrustedProxies string

	AuthRateLimitPermits       int
	AuthRateLimitWindowSeconds int

	CorsAllowedOrigins []string

	OtelServiceName  string
	OtelEndpoint     string
	OtelHttpEndpoint string
	OtelProtocol     string
	// OtelMetricExportInterval is OTEL_METRIC_EXPORT_INTERVAL (milliseconds, default 60000).
	OtelMetricExportInterval time.Duration
}

func LoadConfigFromEnv() (Config, error) {
	port := FirstNonEmpty(os.Getenv("PORT"), os.Getenv("ASPNETCORE_HTTP_PORTS"), "8080")
	if idx := strings.Index(port, ";"); idx >= 0 {
		port = port[:idx]
	}

	rawDB := FirstNonEmpty(os.Getenv("DATABASE_URL"), os.Getenv("ConnectionStrings__Database"))
	if rawDB == "" {
		rawDB = "postgres://modular_monolith:modular_monolith_dev_password@localhost:5432/modular_monolith?sslmode=disable"
	}
	dbURL, err := ParseDatabaseURL(rawDB)
	if err != nil {
		return Config{}, err
	}

	authMode := FirstNonEmpty(os.Getenv("Authentication__Mode"), os.Getenv("AUTH_MODE"), "LocalJwt")
	if !strings.EqualFold(authMode, "LocalJwt") && !strings.EqualFold(authMode, "Oidc") {
		return Config{}, fmt.Errorf("Authentication__Mode must be LocalJwt or Oidc")
	}
	envName := FirstNonEmpty(os.Getenv("ASPNETCORE_ENVIRONMENT"), os.Getenv("APP_ENV"), os.Getenv("GO_ENV"))
	isDevelopment := strings.EqualFold(envName, "Development")

	secretKey := FirstNonEmpty(
		os.Getenv("Jwt__SecretKey"),
		os.Getenv("JWT_SECRET_KEY"),
	)
	if secretKey == "" && isDevelopment {
		secretKey = "modular-monolith-local-development-jwt-signing-key-do-not-use-in-production-64b!"
	}
	if strings.EqualFold(authMode, "LocalJwt") {
		if len([]byte(secretKey)) < 64 {
			return Config{}, fmt.Errorf("Jwt__SecretKey must be at least 64 bytes for HS512 when Authentication__Mode is LocalJwt")
		}
		if !isDevelopment && isKnownInsecureJwtSecret(secretKey) {
			return Config{}, fmt.Errorf("Jwt__SecretKey cannot use a development or placeholder secret outside Development")
		}
	}

	oidcAuthority := FirstNonEmpty(os.Getenv("Authentication__Oidc__Authority"), os.Getenv("AUTH_OIDC_AUTHORITY"))
	if strings.EqualFold(authMode, "Oidc") && oidcAuthority == "" {
		return Config{}, fmt.Errorf("Authentication__Oidc__Authority must be configured when Authentication__Mode is Oidc")
	}

	oidcAudience := FirstNonEmpty(os.Getenv("Authentication__Oidc__Audience"), os.Getenv("AUTH_OIDC_AUDIENCE"))
	if strings.EqualFold(authMode, "Oidc") && oidcAudience == "" {
		return Config{}, fmt.Errorf("Authentication__Oidc__Audience must be configured in Oidc mode")
	}
	firstAdminEmail := FirstNonEmpty(os.Getenv("FirstAdmin__Email"), os.Getenv("FIRST_ADMIN_EMAIL"))
	firstAdminPassword := os.Getenv("FirstAdmin__Password") // not trimmed: login compares it as typed
	if firstAdminPassword == "" {
		firstAdminPassword = os.Getenv("FIRST_ADMIN_PASSWORD")
	}
	if strings.EqualFold(authMode, "LocalJwt") && (firstAdminEmail == "") != (firstAdminPassword == "") {
		return Config{}, fmt.Errorf("FirstAdmin__Email and FirstAdmin__Password must be configured together")
	}
	origins := collectCorsOrigins()

	transport := FirstNonEmpty(os.Getenv("EventBus__Transport"), "InMemory")
	switch {
	case strings.EqualFold(transport, "InMemory"):
		transport = "InMemory"
	case strings.EqualFold(transport, "RabbitMq"):
		transport = "RabbitMq"
	default:
		return Config{}, fmt.Errorf("EventBus__Transport must be InMemory or RabbitMq")
	}

	settings := &envSettings{}
	cfg := Config{
		Port:                     port,
		DatabaseURL:              dbURL,
		ApplyMigrationsOnStartup: settings.boolean([]string{"Database__ApplyMigrationsOnStartup", "DATABASE_APPLY_MIGRATIONS"}, true),
		SeedDemoData:             settings.boolean([]string{"Database__SeedDemoData", "DATABASE_SEED_DEMO_DATA"}, true) && isDevelopment && strings.EqualFold(authMode, "LocalJwt"),

		FirstAdminEmail:       firstAdminEmail,
		FirstAdminPassword:    firstAdminPassword,
		FirstAdminOidcSubject: FirstNonEmpty(os.Getenv("FirstAdmin__OidcSubject"), os.Getenv("FIRST_ADMIN_OIDC_SUBJECT")),

		AuthMode:                 authMode,
		OidcAuthority:            oidcAuthority,
		OidcAudience:             oidcAudience,
		OidcMetadataAddress:      FirstNonEmpty(os.Getenv("Authentication__Oidc__MetadataAddress"), os.Getenv("AUTH_OIDC_METADATA_ADDRESS")),
		OidcRequireHttpsMetadata: settings.boolean([]string{"Authentication__Oidc__RequireHttpsMetadata", "AUTH_OIDC_REQUIRE_HTTPS"}, true),
		OidcAutoProvisionUsers:   settings.boolean([]string{"Authentication__Oidc__AutoProvisionUsers", "AUTH_OIDC_AUTO_PROVISION_USERS"}, true),

		JwtIssuer:              FirstNonEmpty(os.Getenv("Jwt__Issuer"), os.Getenv("JWT_ISSUER"), "modular-monolith-api"),
		JwtAudience:            FirstNonEmpty(os.Getenv("Jwt__Audience"), os.Getenv("JWT_AUDIENCE"), "modular-monolith-web"),
		JwtSecretKey:           secretKey,
		JwtExpirationInMinutes: settings.integer([]string{"Jwt__ExpirationInMinutes", "JWT_EXPIRATION_MINUTES"}, 60),

		EventBusChannelCapacity:     settings.integer([]string{"EventBus__ChannelCapacity", "EVENTBUS_CHANNEL_CAPACITY"}, 1024),
		EventBusMaxDeliveryAttempts: settings.integer([]string{"EventBus__MaxDeliveryAttempts", "EVENTBUS_MAX_DELIVERY_ATTEMPTS"}, 3),
		EventBusInitialRetryDelayMs: settings.integer([]string{"EventBus__InitialRetryDelayMs", "EVENTBUS_INITIAL_RETRY_DELAY_MS"}, 75),
		EventBusConsumerConcurrency: settings.integer([]string{"EventBus__ConsumerConcurrency"}, 4),
		EventBusTransport:           transport,
		RabbitMQURL:                 FirstNonEmpty(os.Getenv("EventBus__RabbitMq__ConnectionString"), "amqp://guest:guest@localhost:5672/"),
		RabbitMQExchange:            FirstNonEmpty(os.Getenv("EventBus__RabbitMq__Exchange"), "integration-events"),

		OutboxMaxAttempts:       settings.integer([]string{"Outbox__MaxAttempts"}, 10),
		OutboxRetryDelaySeconds: settings.integer([]string{"Outbox__RetryDelaySeconds"}, 30),
		OutboxRetentionDays:     settings.integer([]string{"Outbox__RetentionDays"}, 7),
		OutboxWorkers:           settings.integer([]string{"Outbox__Workers"}, 4),
		TrustedProxies:          os.Getenv("ForwardedHeaders__TrustedProxies"),

		AuthRateLimitPermits:       settings.integer([]string{"RateLimiting__AuthPermitLimit"}, 20),
		AuthRateLimitWindowSeconds: settings.integer([]string{"RateLimiting__AuthWindowSeconds"}, 60),

		CorsAllowedOrigins: origins,

		OtelServiceName:          FirstNonEmpty(os.Getenv("OTEL_SERVICE_NAME"), "ModularMonolith.Api"),
		OtelEndpoint:             strings.TrimSpace(os.Getenv("OTEL_EXPORTER_OTLP_ENDPOINT")),
		OtelHttpEndpoint:         strings.TrimSpace(os.Getenv("OTEL_EXPORTER_OTLP_HTTP_ENDPOINT")),
		OtelProtocol:             strings.TrimSpace(os.Getenv("OTEL_EXPORTER_OTLP_PROTOCOL")),
		OtelMetricExportInterval: time.Duration(settings.integer([]string{"OTEL_METRIC_EXPORT_INTERVAL"}, 60000)) * time.Millisecond,
	}
	if settings.err != nil {
		return Config{}, settings.err
	}
	return cfg, nil
}

// ParseDatabaseURL accepts either a standard postgres:// URL or an ADO.NET/Npgsql key=value string.
func ParseDatabaseURL(raw string) (string, error) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return "", fmt.Errorf("database connection string is empty")
	}
	lower := strings.ToLower(trimmed)
	if strings.HasPrefix(lower, "postgres://") || strings.HasPrefix(lower, "postgresql://") {
		if u, err := url.Parse(trimmed); err == nil && u.Query().Get("sslmode") != "" {
			if _, err := postgresSSLMode(u.Query().Get("sslmode")); err != nil {
				return "", err
			}
		}
		return trimmed, nil
	}

	kv, err := databaseSettings(trimmed)
	if err != nil {
		return "", err
	}
	if firstMapVal(kv, "host", "server", "data source", "port", "database", "initial catalog", "username", "user id", "userid", "uid", "user", "password", "pwd") == "" {
		return "", fmt.Errorf("database connection string has no PostgreSQL settings")
	}

	host := firstMapVal(kv, "host", "server", "data source")
	if host == "" {
		host = "localhost"
	}
	port := firstMapVal(kv, "port")
	if port == "" {
		port = "5432"
	}
	database := firstMapVal(kv, "database", "initial catalog")
	if database == "" {
		database = "modular_monolith"
	}
	username := firstMapVal(kv, "username", "user id", "userid", "uid", "user")
	password := firstMapVal(kv, "password", "pwd")
	sslMode, err := postgresSSLMode(FirstNonEmpty(firstMapVal(kv, "ssl mode", "sslmode"), "disable"))
	if err != nil {
		return "", err
	}

	u := &url.URL{
		Scheme: "postgres",
		Host:   fmt.Sprintf("%s:%s", host, port),
		Path:   "/" + database,
	}
	if username != "" {
		if password != "" {
			u.User = url.UserPassword(username, password)
		} else {
			u.User = url.User(username)
		}
	}
	q := u.Query()
	q.Set("sslmode", sslMode)
	u.RawQuery = q.Encode()
	return u.String(), nil
}

func collectCorsOrigins() []string {
	var out []string
	for i := 0; i < 10; i++ {
		v := strings.TrimSpace(os.Getenv(fmt.Sprintf("Cors__AllowedOrigins__%d", i)))
		if v != "" {
			out = append(out, v)
		}
	}
	if len(out) == 0 {
		out = []string{
			"http://localhost:3000",
			"http://127.0.0.1:3000",
			"http://localhost:5173",
			"http://127.0.0.1:5173",
		}
	}
	return out
}

func isKnownInsecureJwtSecret(secret string) bool {
	lower := strings.ToLower(secret)
	return strings.HasPrefix(lower, "modular-monolith-local-development-jwt-signing-key") ||
		strings.HasPrefix(lower, "replace-with-") ||
		strings.Contains(lower, "change-in-production")
}

// FirstNonEmpty returns the first non-blank value, trimmed.
func FirstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if strings.TrimSpace(v) != "" {
			return strings.TrimSpace(v)
		}
	}
	return ""
}

func firstMapVal(m map[string]string, keys ...string) string {
	for _, k := range keys {
		if v, ok := m[k]; ok && v != "" {
			return v
		}
	}
	return ""
}

// envSettings reads typed settings and keeps the first value that could not be read, so startup stops on it
// instead of silently using the default.
type envSettings struct {
	err error
}

func (s *envSettings) boolean(keys []string, fallback bool) bool {
	return readSetting(s, keys, fallback, "true or false", func(raw string) (bool, bool) {
		switch strings.ToLower(raw) {
		case "true", "1", "yes", "on":
			return true, true
		case "false", "0", "no", "off":
			return false, true
		default:
			return false, false
		}
	})
}

func (s *envSettings) integer(keys []string, fallback int) int {
	return readSetting(s, keys, fallback, "a whole number", func(raw string) (int, bool) {
		n, err := strconv.Atoi(raw)
		return n, err == nil
	})
}

// readSetting parses the first key that has a value.
func readSetting[T any](s *envSettings, keys []string, fallback T, expected string, parse func(raw string) (T, bool)) T {
	for _, k := range keys {
		raw := strings.TrimSpace(os.Getenv(k))
		if raw == "" {
			continue
		}
		value, ok := parse(raw)
		if !ok && s.err == nil {
			s.err = fmt.Errorf("%s must be %s, got %q", k, expected, raw)
		}
		return value
	}
	return fallback
}

// postgresSSLMode returns the libpq name of an sslmode, also from its Npgsql spelling (VerifyFull).
func postgresSSLMode(value string) (string, error) {
	switch mode := strings.ToLower(value); mode {
	case "disable", "allow", "prefer", "require", "verify-ca", "verify-full":
		return mode, nil
	case "verifyca":
		return "verify-ca", nil
	case "verifyfull":
		return "verify-full", nil
	default:
		return "", fmt.Errorf("unknown SSL Mode %q in the database connection string", value)
	}
}

// Npgsql accepts either quote around a value. A doubled matching quote escapes it.
func databaseSettings(raw string) (map[string]string, error) {
	settings := make(map[string]string)
	for raw != "" {
		i := strings.IndexAny(raw, "=;")
		if i < 0 {
			break
		}
		if raw[i] == ';' {
			raw = raw[i+1:]
			continue
		}
		key := strings.ToLower(strings.TrimSpace(raw[:i]))
		raw = strings.TrimSpace(raw[i+1:])
		if raw == "" || (raw[0] != '"' && raw[0] != '\'') {
			value, rest, _ := strings.Cut(raw, ";")
			settings[key] = strings.TrimSpace(value)
			raw = rest
			continue
		}
		quote := raw[0]
		raw = raw[1:]
		var value strings.Builder
		for {
			end := strings.IndexByte(raw, quote)
			if end < 0 {
				return nil, fmt.Errorf("unterminated quoted database setting")
			}
			value.WriteString(raw[:end])
			raw = raw[end+1:]
			if raw == "" || raw[0] != quote {
				break
			}
			value.WriteByte(quote)
			raw = raw[1:]
		}
		settings[key] = value.String()
		raw = strings.TrimSpace(raw)
		if raw != "" && raw[0] != ';' {
			return nil, fmt.Errorf("unexpected characters after quoted database setting")
		}
	}
	return settings, nil
}
