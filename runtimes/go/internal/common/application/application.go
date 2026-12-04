package application

import (
	"context"
	"strings"
	"time"
	"unicode"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

// Clock abstracts UTC time retrieval for deterministic testing.
type Clock interface {
	NowUTC() time.Time
}

// Cache abstracts in-memory TTL caching (e.g., RBAC permission lookups).
type Cache interface {
	Get(key string) (any, bool)
	Set(key string, val any, ttl time.Duration)
	Remove(key string)
}

// UserPermissions holds the resolved internal user ID and RBAC permission codes.
type UserPermissions struct {
	UserID      uuid.UUID
	Permissions map[string]struct{}
}

func (u UserPermissions) Has(permission string) bool {
	_, ok := u.Permissions[permission]
	return ok
}

// ExternalIdentity holds claims extracted from an external OIDC bearer token.
type ExternalIdentity struct {
	IdentityID string
	Email      string
	FirstName  string
	LastName   string
}

// TokenClaims represents validated bearer token claims attached to an HTTP request.
type TokenClaims struct {
	Subject    string
	IdentityID string
	Email      string
	IsOIDC     bool
	FirstName  string
	LastName   string
}

// TokenVerifier validates incoming Bearer tokens and returns extracted claims.
type TokenVerifier interface {
	VerifyToken(tokenString string) (TokenClaims, error)
}

// PermissionService resolves RBAC permissions from Users module (with caching & optional OIDC JIT provisioning).
type PermissionService interface {
	GetUserPermissions(ctx context.Context, identityID string) (domain.Result[UserPermissions], error)
	GetOrProvisionExternalUser(ctx context.Context, ext ExternalIdentity) (domain.Result[UserPermissions], error)
}

// IntegrationEvent is implemented by all immutable cross-module integration events.
type IntegrationEvent interface {
	EventID() uuid.UUID
	OccurredOnUTC() time.Time
	EventTypeName() string
}

// EventBus publishes integration events to topic-routed bounded subscriber channels.
type EventBus interface {
	Publish(ctx context.Context, evt IntegrationEvent) error
}

// SpanRecorder optionally records distributed tracing spans across HTTP, Outbox, EventBus, and Inbox boundaries.
type SpanRecorder interface {
	RecordSpan(name string, kind int, traceParent string, startUTC, endUTC time.Time, attrs map[string]string, errMsg string) string
}

const (
	SpanKindInternal = 1
	SpanKindServer   = 2
	SpanKindClient   = 3
	SpanKindProducer = 4
	SpanKindConsumer = 5
)

// PagedList wraps paginated query projections in the exact wire contract.
type PagedList[T any] struct {
	Items           []T  `json:"items"`
	Page            int  `json:"page"`
	PageSize        int  `json:"pageSize"`
	TotalCount      int  `json:"totalCount"`
	HasNextPage     bool `json:"hasNextPage"`
	HasPreviousPage bool `json:"hasPreviousPage"`
}

func NewPagedList[T any](items []T, page, pageSize, totalCount int) PagedList[T] {
	if items == nil {
		items = make([]T, 0)
	}
	return PagedList[T]{
		Items:           items,
		Page:            page,
		PageSize:        pageSize,
		TotalCount:      totalCount,
		HasNextPage:     page*pageSize < totalCount,
		HasPreviousPage: page > 1,
	}
}

// BuildTopicName converts an IntegrationEvent type name into a kebab-case topic name.
// Example: "OrderStockReservedIntegrationEvent" -> "order-stock-reserved".
func BuildTopicName(eventTypeName string) string {
	raw := strings.TrimSpace(eventTypeName)
	const suffix = "IntegrationEvent"
	if strings.HasSuffix(raw, suffix) && len(raw) > len(suffix) {
		raw = raw[:len(raw)-len(suffix)]
	}

	var b strings.Builder
	for i, ch := range raw {
		if i > 0 && unicode.IsUpper(ch) {
			b.WriteByte('-')
		}
		b.WriteRune(unicode.ToLower(ch))
	}
	return b.String()
}

type traceParentKey struct{}

// WithTraceParent attaches a W3C traceparent string to a context.
func WithTraceParent(ctx context.Context, traceParent string) context.Context {
	if strings.TrimSpace(traceParent) == "" {
		return ctx
	}
	return context.WithValue(ctx, traceParentKey{}, traceParent)
}

// TraceParentFromContext extracts a W3C traceparent string from a context if present.
func TraceParentFromContext(ctx context.Context) string {
	if ctx == nil {
		return ""
	}
	if v, ok := ctx.Value(traceParentKey{}).(string); ok {
		return v
	}
	return ""
}

type deliveryConfirmationKey struct{}

// WithConfirmedDelivery marks a publication from the outbox. Its producer must
// retain the durable source row until every subscriber commits its inbox.
func WithConfirmedDelivery(ctx context.Context) context.Context {
	return context.WithValue(ctx, deliveryConfirmationKey{}, true)
}

func RequiresConfirmedDelivery(ctx context.Context) bool {
	confirmed, _ := ctx.Value(deliveryConfirmationKey{}).(bool)
	return confirmed
}
