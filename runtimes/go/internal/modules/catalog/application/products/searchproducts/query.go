package searchproducts

import "github.com/google/uuid"

type Query struct {
	Search     string
	CategoryID *uuid.UUID
	Status     string
	Page       int
	PageSize   int
}
