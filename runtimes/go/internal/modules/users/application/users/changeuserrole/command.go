package changeuserrole

import "github.com/google/uuid"

type Command struct {
	UserID   uuid.UUID
	RoleName string
}
