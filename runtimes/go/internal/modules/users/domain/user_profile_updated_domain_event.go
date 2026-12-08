package domain

import (
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

const EventTypeUserProfileUpdated = "UserProfileUpdatedDomainEvent"

type UserProfileUpdatedDomainEvent struct {
	domain.BaseDomainEvent
	UserID    uuid.UUID `json:"userId"`
	FirstName string    `json:"firstName"`
	LastName  string    `json:"lastName"`
}

func NewUserProfileUpdatedDomainEvent(userID uuid.UUID, firstName, lastName string, now time.Time) UserProfileUpdatedDomainEvent {
	return UserProfileUpdatedDomainEvent{
		BaseDomainEvent: domain.BaseDomainEvent{
			ID:            uuid.Must(uuid.NewV7()),
			OccurredAtUTC: now.UTC(),
			Type:          EventTypeUserProfileUpdated,
		},
		UserID:    userID,
		FirstName: firstName,
		LastName:  lastName,
	}
}
