package domain

import (
	"slices"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

// User is the aggregate root for identity, credentials, and RBAC role assignments.
type User struct {
	domain.Aggregate
	ID           uuid.UUID
	Email        string
	FirstName    string
	LastName     string
	PasswordHash *string
	IdentityID   string
	IsActive     bool
	CreatedAtUTC time.Time
	Roles        []Role
}

func CreateUser(email, firstName, lastName, passwordHash string, initialRole Role, createdAtUTC time.Time) domain.Result[*User] {
	if strings.TrimSpace(email) == "" {
		return domain.Failure[*User](domain.NewProblem("Users.InvalidEmail", "Email is required."))
	}
	id := uuid.Must(uuid.NewV7())
	u := &User{
		ID:           id,
		Email:        strings.ToLower(strings.TrimSpace(email)),
		FirstName:    strings.TrimSpace(firstName),
		LastName:     strings.TrimSpace(lastName),
		PasswordHash: &passwordHash,
		IdentityID:   id.String(),
		IsActive:     true,
		CreatedAtUTC: createdAtUTC.UTC(),
		Roles:        []Role{initialRole},
	}
	u.Raise(NewUserRegisteredDomainEvent(u.ID, u.CreatedAtUTC))
	return domain.Success(u)
}

func CreateUserFromExternalIdentity(identityID, email, firstName, lastName string, initialRole Role, createdAtUTC time.Time) domain.Result[*User] {
	if strings.TrimSpace(identityID) == "" {
		return domain.Failure[*User](domain.NewProblem("Users.InvalidIdentityId", "External identity subject is required."))
	}
	if strings.TrimSpace(email) == "" {
		return domain.Failure[*User](domain.NewProblem("Users.InvalidEmail", "Email is required."))
	}
	u := &User{
		ID:           uuid.Must(uuid.NewV7()),
		Email:        strings.ToLower(strings.TrimSpace(email)),
		FirstName:    strings.TrimSpace(firstName),
		LastName:     strings.TrimSpace(lastName),
		PasswordHash: nil,
		IdentityID:   strings.TrimSpace(identityID),
		IsActive:     true,
		CreatedAtUTC: createdAtUTC.UTC(),
		Roles:        []Role{initialRole},
	}
	u.Raise(NewUserRegisteredDomainEvent(u.ID, u.CreatedAtUTC))
	return domain.Success(u)
}

func (u *User) UpdateProfile(firstName, lastName string, now time.Time) {
	tf := strings.TrimSpace(firstName)
	tl := strings.TrimSpace(lastName)
	if u.FirstName == tf && u.LastName == tl {
		return
	}
	u.FirstName = tf
	u.LastName = tl
	u.Raise(NewUserProfileUpdatedDomainEvent(u.ID, u.Email, u.FirstName, u.LastName, now))
}

// IsActiveAdministrator tells whether the user can sign in with the Admin role.
func (u *User) IsActiveAdministrator() bool {
	return u.IsActive && slices.Contains(u.Roles, RoleAdmin)
}

func (u *User) SetSingleRole(role Role) {
	u.Roles = []Role{role}
}
