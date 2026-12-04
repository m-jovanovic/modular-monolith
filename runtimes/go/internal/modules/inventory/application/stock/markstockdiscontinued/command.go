package markstockdiscontinued

import "github.com/google/uuid"

type Command struct {
	ProductID uuid.UUID
}
