package domain

import "github.com/google/uuid"

// JWTProvider abstracts JWT issuance for authenticated sessions.
type JWTProvider interface {
	CreateToken(userID uuid.UUID, identityID, email string, roles []string) (string, error)
}
