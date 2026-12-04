package getorders

import "github.com/google/uuid"

type Query struct {
	CustomerID *uuid.UUID
	Status     string
	Page       int
	PageSize   int
}
