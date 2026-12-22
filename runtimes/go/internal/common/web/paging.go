package web

import (
	"net/url"
	"strconv"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

// PagingFromQuery reads ?page= and ?pageSize=, defaulting to page 1 of DefaultPageSize.
func PagingFromQuery(q url.Values) (int, int) {
	page := 1
	if p, err := strconv.Atoi(q.Get("page")); err == nil {
		page = p
	}
	pageSize := domain.DefaultPageSize
	if ps, err := strconv.Atoi(q.Get("pageSize")); err == nil {
		pageSize = ps
	}
	return page, pageSize
}
