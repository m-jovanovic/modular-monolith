package web

import (
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/google/uuid"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

// PagingFromQuery reads ?page= and ?pageSize=, defaulting to page 1 of DefaultPageSize. Like the other readers
// here it answers 400 and returns false for a value that does not parse.
func PagingFromQuery(w http.ResponseWriter, q url.Values) (page, pageSize int, ok bool) {
	if page, ok = IntFromQuery(w, q, "page", 1); !ok {
		return 0, 0, false
	}
	pageSize, ok = IntFromQuery(w, q, "pageSize", domain.DefaultPageSize)
	return page, pageSize, ok
}

// IntFromQuery reads an optional whole number.
func IntFromQuery(w http.ResponseWriter, q url.Values, name string, fallback int) (int, bool) {
	raw := strings.TrimSpace(q.Get(name))
	if raw == "" {
		return fallback, true
	}
	value, err := strconv.Atoi(raw)
	if err != nil {
		WriteProblem(w, invalidJSON())
		return 0, false
	}
	return value, true
}

// FlagFromQuery reads an optional boolean, false when it is missing.
func FlagFromQuery(w http.ResponseWriter, q url.Values, name string) (value, ok bool) {
	raw := strings.TrimSpace(q.Get(name))
	if raw == "" {
		return false, true
	}
	value, err := strconv.ParseBool(strings.ToLower(raw))
	if err != nil {
		WriteProblem(w, invalidJSON())
		return false, false
	}
	return value, true
}

// UUIDFromQuery reads an optional UUID, nil when it is missing. An unreadable one is a "<Field>.Invalid" error.
func UUIDFromQuery(w http.ResponseWriter, q url.Values, name string) (*uuid.UUID, bool) {
	raw := strings.TrimSpace(q.Get(name))
	if raw == "" {
		return nil, true
	}
	id, err := uuid.Parse(raw)
	if err != nil {
		field := strings.ToUpper(name[:1]) + name[1:]
		WriteProblem(w, domain.NewValidation(domain.NewValidationFieldError(field+".Invalid", name+" must be a valid UUID.")))
		return nil, false
	}
	return &id, true
}
