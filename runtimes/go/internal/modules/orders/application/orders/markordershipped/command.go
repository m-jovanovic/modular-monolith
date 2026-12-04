package markordershipped

import "github.com/google/uuid"

type Command struct {
	OrderID      uuid.UUID
	Carrier      string
	TrackingCode string
}
