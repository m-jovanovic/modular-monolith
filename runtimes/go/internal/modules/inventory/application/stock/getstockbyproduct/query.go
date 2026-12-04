package getstockbyproduct

import "github.com/google/uuid"

type Query struct {
	ProductID uuid.UUID
}
