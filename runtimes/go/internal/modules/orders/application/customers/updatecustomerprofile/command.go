package updatecustomerprofile

import "github.com/google/uuid"

type Command struct {
	UserID    uuid.UUID
	FirstName string
	LastName  string
}
