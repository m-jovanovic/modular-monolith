package domain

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

// DefaultPageSize and MaxPageSize bound every paged list endpoint.
const (
	DefaultPageSize = 25
	MaxPageSize     = 100
)

// NormalizePaging clamps a requested page to at least 1 and the page size to 1..MaxPageSize.
func NormalizePaging(page, pageSize int) (int, int, int) {
	page = max(page, 1)
	pageSize = min(max(pageSize, 1), MaxPageSize)
	return page, pageSize, (page - 1) * pageSize
}
