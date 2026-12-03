package integrationevents

import (
	"time"

	"github.com/google/uuid"
)

const (
	EventNameUserRegistered     = "UserRegisteredIntegrationEvent"
	EventNameUserProfileUpdated = "UserProfileUpdatedIntegrationEvent"
)

type UserRegisteredIntegrationEvent struct {
	ID            uuid.UUID `json:"id"`
	OccurredAtUTC time.Time `json:"occurredOnUtc"`
	UserID        uuid.UUID `json:"userId"`
	Email         string    `json:"email"`
	FirstName     string    `json:"firstName"`
	LastName      string    `json:"lastName"`
}

func (e UserRegisteredIntegrationEvent) EventID() uuid.UUID       { return e.ID }
func (e UserRegisteredIntegrationEvent) OccurredOnUTC() time.Time { return e.OccurredAtUTC }
func (e UserRegisteredIntegrationEvent) EventTypeName() string    { return EventNameUserRegistered }

type UserProfileUpdatedIntegrationEvent struct {
	ID            uuid.UUID `json:"id"`
	OccurredAtUTC time.Time `json:"occurredOnUtc"`
	UserID        uuid.UUID `json:"userId"`
	FirstName     string    `json:"firstName"`
	LastName      string    `json:"lastName"`
}

func (e UserProfileUpdatedIntegrationEvent) EventID() uuid.UUID       { return e.ID }
func (e UserProfileUpdatedIntegrationEvent) OccurredOnUTC() time.Time { return e.OccurredAtUTC }
func (e UserProfileUpdatedIntegrationEvent) EventTypeName() string    { return EventNameUserProfileUpdated }
