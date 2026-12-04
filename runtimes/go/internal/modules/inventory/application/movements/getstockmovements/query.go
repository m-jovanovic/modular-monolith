package getstockmovements

import "github.com/google/uuid"

type Query struct {
	ProductID *uuid.UUID
	Limit     int
}
