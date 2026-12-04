package getshipments

import "github.com/google/uuid"

type Query struct {
	CustomerID *uuid.UUID
	Status     string
}
