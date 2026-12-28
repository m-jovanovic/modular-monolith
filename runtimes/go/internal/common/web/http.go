package web

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"reflect"
	"runtime/debug"
	"strconv"
	"strings"
	"time"
	"unicode/utf16"
	"unicode/utf8"

	"github.com/google/uuid"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

// ProblemDetails matches the RFC 7231/9457 ProblemDetails response envelope.
type ProblemDetails struct {
	Type   string         `json:"type"`
	Title  string         `json:"title"`
	Status int            `json:"status"`
	Detail string         `json:"detail"`
	Errors []domain.Error `json:"errors,omitempty"`
}

// WriteJSON serializes a response payload as UTF-8 JSON with the given HTTP status code.
func WriteJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

// WriteProblem maps a domain.Error into an RFC 7231/9457 ProblemDetails JSON response.
func WriteProblem(w http.ResponseWriter, err domain.Error) {
	problem := ProblemDetails{Title: err.Code, Detail: err.Description}

	switch err.Type {
	case domain.ErrorTypeValidation:
		problem.Type = "https://tools.ietf.org/html/rfc7231#section-6.5.1"
		problem.Status = http.StatusBadRequest
		problem.Errors = err.ValidationErrors
	case domain.ErrorTypeProblem:
		problem.Type = "https://tools.ietf.org/html/rfc7231#section-6.5.1"
		problem.Status = http.StatusBadRequest
		if err.Code == requestTooLargeCode {
			problem.Type = "https://tools.ietf.org/html/rfc7231#section-6.5.11"
			problem.Status = http.StatusRequestEntityTooLarge
		}
	case domain.ErrorTypeNotFound:
		problem.Type = "https://tools.ietf.org/html/rfc7231#section-6.5.4"
		problem.Status = http.StatusNotFound
	case domain.ErrorTypeConflict:
		problem.Type = "https://tools.ietf.org/html/rfc7231#section-6.5.8"
		problem.Status = http.StatusConflict
	default:
		problem = ProblemDetails{
			Type:   "https://tools.ietf.org/html/rfc7231#section-6.6.1",
			Title:  "Server failure",
			Status: http.StatusInternalServerError,
			Detail: "An unexpected error occurred.",
		}
	}
	writeProblemDetails(w, problem)
}

func writeProblemDetails(w http.ResponseWriter, problem ProblemDetails) {
	w.Header().Set("Content-Type", "application/problem+json; charset=utf-8")
	w.WriteHeader(problem.Status)
	_ = json.NewEncoder(w).Encode(problem)
}

// WriteUnexpectedError writes a 500 ProblemDetails response for unexpected infrastructure errors.
func WriteUnexpectedError(w http.ResponseWriter, err error) {
	slog.Error("unexpected error while handling a request", "error", err)
	WriteProblem(w, domain.NewFailure("Server.Failure", "An unexpected error occurred."))
}

// MaxRequestBodyBytes caps every JSON request body. A larger body is refused with 413 before it is buffered.
const MaxRequestBodyBytes = 1 << 20

const requestTooLargeCode = "Request.TooLarge"

func requestTooLarge() domain.Error {
	return domain.NewProblem(requestTooLargeCode, "The request body exceeds the 1 MB limit.")
}

func invalidJSON() domain.Error {
	return domain.NewValidation(domain.NewValidationFieldError("Request.InvalidJson", "The request body is not valid JSON for this endpoint."))
}

// StringOr applies the default when an optional JSON string is missing or null. Use *string
// in request structs so a final null clears any earlier value, including case variants of the key.
func StringOr(value *string, fallback string) string {
	if value == nil {
		return fallback
	}
	return *value
}

// DecodeJSON decodes a required JSON request body into dst. A missing body, malformed JSON, a value of the
// wrong type, null for a number, boolean or UUID field, or text PostgreSQL cannot store is a 400 Request.InvalidJson (spec §5.1). A body over
// MaxRequestBodyBytes is a 413 Request.TooLarge.
func DecodeJSON(r *http.Request, dst any) (domain.Error, bool) {
	return decode(r, dst, false)
}

// DecodeOptionalJSON is DecodeJSON for endpoints whose body may be empty: an empty body leaves dst at its defaults.
func DecodeOptionalJSON(r *http.Request, dst any) (domain.Error, bool) {
	return decode(r, dst, true)
}

func decode(r *http.Request, dst any, optional bool) (domain.Error, bool) {
	body, err := io.ReadAll(http.MaxBytesReader(nil, r.Body, MaxRequestBodyBytes))
	if err != nil {
		var tooLarge *http.MaxBytesError
		if errors.As(err, &tooLarge) {
			return requestTooLarge(), false
		}
		return invalidJSON(), false
	}
	if len(bytes.TrimSpace(body)) == 0 {
		if optional {
			return domain.Error{}, true
		}
		return invalidJSON(), false
	}
	var raw any
	if json.Unmarshal(body, &raw) != nil || raw == nil || json.Unmarshal(body, dst) != nil ||
		hasUnreadableText(body) || hasDisallowedValue(raw, reflect.TypeOf(dst)) {
		return invalidJSON(), false
	}
	return domain.Error{}, true
}

// hasUnreadableText reports invalid UTF-8 or an escaped surrogate without its pair. encoding/json silently
// replaces both with U+FFFD. body is valid JSON, so a backslash always starts a complete escape sequence.
func hasUnreadableText(body []byte) bool {
	if !utf8.Valid(body) {
		return true
	}
	escaped := func(i int) (rune, bool) {
		if i+6 > len(body) || body[i] != '\\' || body[i+1] != 'u' {
			return 0, false
		}
		code, err := strconv.ParseUint(string(body[i+2:i+6]), 16, 16)
		return rune(code), err == nil
	}
	for i := 0; i < len(body); i++ {
		if body[i] != '\\' {
			continue
		}
		first, ok := escaped(i)
		if !ok {
			i++
			continue
		}
		i += 5
		if !utf16.IsSurrogate(first) {
			continue
		}
		second, _ := escaped(i + 1)
		if utf16.DecodeRune(first, second) == utf8.RuneError {
			return true
		}
		i += 6
	}
	return false
}

var moneyType = reflect.TypeFor[domain.Money]()

// hasDisallowedValue reports a JSON null where the target field is a number, boolean, UUID or struct, an amount
// written as text, and a NUL character in any text except a password, which is hashed and never stored. Strings,
// pointers, slices and maps accept null (it means "default").
func hasDisallowedValue(raw any, t reflect.Type) bool {
	for t.Kind() == reflect.Pointer {
		t = t.Elem()
	}
	switch value := raw.(type) {
	case string:
		return t == moneyType || strings.ContainsRune(value, 0)
	case map[string]any:
		if t.Kind() != reflect.Struct {
			return false
		}
		for i := range t.NumField() {
			field := t.Field(i)
			name, _, _ := strings.Cut(field.Tag.Get("json"), ",")
			if name == "" || name == "-" {
				continue
			}
			for key, v := range value {
				if !strings.EqualFold(key, name) {
					continue
				}
				if v == nil {
					switch field.Type.Kind() {
					case reflect.Pointer, reflect.Interface, reflect.Slice, reflect.Map, reflect.String:
					default:
						return true
					}
				} else if name != "password" && hasDisallowedValue(v, field.Type) {
					return true
				}
			}
		}
	case []any:
		if t.Kind() == reflect.Slice || t.Kind() == reflect.Array {
			for _, item := range value {
				if item == nil && t.Elem().Kind() == reflect.Struct || item != nil && hasDisallowedValue(item, t.Elem()) {
					return true
				}
			}
		}
	}
	return false
}

// ParsePathUUID parses a route parameter UUID. A value that is not a UUID matches no resource: 404 General.NotFound.
func ParsePathUUID(w http.ResponseWriter, r *http.Request, paramName string) (uuid.UUID, bool) {
	id, err := uuid.Parse(r.PathValue(paramName))
	if err != nil {
		WriteRoutingProblem(w, http.StatusNotFound)
		return uuid.Nil, false
	}
	return id, true
}

// WriteServiceUnavailable writes a 503 ProblemDetails for a dependency that is unreachable right now.
func WriteServiceUnavailable(w http.ResponseWriter, detail string) {
	writeProblemDetails(w, ProblemDetails{
		Type:   "https://tools.ietf.org/html/rfc7231#section-6.6.4",
		Title:  "General.ServiceUnavailable",
		Status: http.StatusServiceUnavailable,
		Detail: detail,
	})
}

// WriteRoutingProblem writes the 404 General.NotFound or 405 General.MethodNotAllowed ProblemDetails body.
func WriteRoutingProblem(w http.ResponseWriter, status int) {
	problem := ProblemDetails{
		Type:   "https://tools.ietf.org/html/rfc9110#section-15.5.5",
		Title:  "General.NotFound",
		Status: http.StatusNotFound,
		Detail: "The requested resource was not found.",
	}
	if status == http.StatusMethodNotAllowed {
		problem = ProblemDetails{
			Type:   "https://tools.ietf.org/html/rfc9110#section-15.5.6",
			Title:  "General.MethodNotAllowed",
			Status: http.StatusMethodNotAllowed,
			Detail: "The HTTP method is not allowed for this resource.",
		}
	}
	writeProblemDetails(w, problem)
}

// CORSMiddleware applies allowed-origin CORS headers and handles OPTIONS preflight requests.
func CORSMiddleware(allowedOrigins []string, next http.Handler) http.Handler {
	originSet := make(map[string]struct{}, len(allowedOrigins))
	for _, o := range allowedOrigins {
		originSet[strings.TrimRight(o, "/")] = struct{}{}
	}

	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		origin := strings.TrimRight(strings.TrimSpace(r.Header.Get("Origin")), "/")
		if origin != "" {
			if _, allowed := originSet[origin]; allowed {
				w.Header().Set("Access-Control-Allow-Origin", r.Header.Get("Origin"))
				w.Header().Set("Vary", "Origin")
				w.Header().Set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS")
				reqHeaders := r.Header.Get("Access-Control-Request-Headers")
				if reqHeaders == "" {
					reqHeaders = "Authorization, Content-Type, Accept, traceparent"
				}
				w.Header().Set("Access-Control-Allow-Headers", reqHeaders)
			}
		}

		if r.Method == http.MethodOptions {
			w.WriteHeader(http.StatusNoContent)
			return
		}

		next.ServeHTTP(w, r)
	})
}

type statusRecorder struct {
	http.ResponseWriter
	status int
}

func (sr *statusRecorder) WriteHeader(code int) {
	sr.status = code
	sr.ResponseWriter.WriteHeader(code)
}

// routeKey carries a *string the Router fills with the matched "METHOD /pattern", so the
// request-duration metric is labelled by route template, never by raw path.
type routeKey struct{}

// recordRequestDuration records http.server.request.duration with the semantic-convention attributes.
func recordRequestDuration(telemetry *common.Telemetry, method, route string, status int, start time.Time) {
	if !telemetry.Exporting() {
		return
	}
	attrs := map[string]string{
		"http.request.method":       knownMethod(method),
		"http.response.status_code": strconv.Itoa(status),
	}
	if _, template, ok := strings.Cut(route, " "); ok {
		attrs["http.route"] = template
	}
	telemetry.Metrics().Record(common.MetricHTTPServerRequestDuration, time.Since(start).Seconds(), attrs)
}

// knownMethod keeps the method metric attribute bounded: any method outside the HTTP standard set is "_OTHER",
// as the OpenTelemetry semantic conventions require.
func knownMethod(method string) string {
	switch method {
	case http.MethodGet, http.MethodHead, http.MethodPost, http.MethodPut, http.MethodPatch,
		http.MethodDelete, http.MethodConnect, http.MethodOptions, http.MethodTrace:
		return method
	default:
		return "_OTHER"
	}
}

// TraceAndRecoveryMiddleware continues the caller's W3C trace or starts one, recovers panics as 500 ProblemDetails, and records HTTP server spans.
func TraceAndRecoveryMiddleware(tracer *common.Telemetry, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		incomingTP := strings.TrimSpace(r.Header.Get("traceparent"))
		_, _, _, activeTP := common.GenerateChildOrRootTraceParent(incomingTP)
		w.Header().Set("traceparent", activeTP)

		route := new(string)
		ctx := context.WithValue(common.WithTraceParent(r.Context(), activeTP), routeKey{}, route)
		rec := &statusRecorder{ResponseWriter: w, status: http.StatusOK}
		startUTC := time.Now().UTC()
		defer func() { recordRequestDuration(tracer, r.Method, *route, rec.status, startUTC) }()

		defer func() {
			errMsg := ""
			if recovered := recover(); recovered != nil {
				slog.ErrorContext(ctx, "panic while handling a request",
					"method", r.Method, "path", r.URL.Path, "panic", recovered, "stack", string(debug.Stack()))
				WriteProblem(rec, domain.NewFailure("Server.Panic", "An unexpected error occurred."))
				errMsg = fmt.Sprintf("panic: %v", recovered)
			} else if rec.status >= 500 {
				errMsg = fmt.Sprintf("HTTP %d", rec.status)
			}
			if !tracer.Exporting() {
				return
			}
			tracer.RecordSpanAs(
				activeTP,
				fmt.Sprintf("%s %s", r.Method, r.URL.Path),
				common.SpanKindServer,
				incomingTP,
				startUTC,
				time.Now().UTC(),
				map[string]string{
					"http.request.method":       r.Method,
					"url.path":                  r.URL.Path,
					"http.response.status_code": strconv.Itoa(rec.status),
				},
				errMsg,
			)
		}()

		next.ServeHTTP(rec, r.WithContext(ctx))
	})
}
