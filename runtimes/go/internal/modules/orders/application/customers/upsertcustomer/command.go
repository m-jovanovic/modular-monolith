package upsertcustomer

import "github.com/google/uuid"

type Command struct {
	UserID    uuid.UUID
	Email     string
	FirstName string
	LastName  string
}
