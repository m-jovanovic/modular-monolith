package domain

import (
	"fmt"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

type Role string

const (
	RoleAdmin             Role = "Admin"
	RoleCatalogManager    Role = "CatalogManager"
	RoleWarehouseOperator Role = "WarehouseOperator"
	RoleCustomer          Role = "Customer"
)

func RoleFromName(name string) (Role, bool) {
	switch strings.TrimSpace(name) {
	case string(RoleAdmin):
		return RoleAdmin, true
	case string(RoleCatalogManager):
		return RoleCatalogManager, true
	case string(RoleWarehouseOperator):
		return RoleWarehouseOperator, true
	case string(RoleCustomer):
		return RoleCustomer, true
	default:
		return "", false
	}
}

const (
	PermUsersRead       = "users:read"
	PermUsersModify     = "users:modify"
	PermCatalogRead     = "catalog:read"
	PermCatalogModify   = "catalog:modify"
	PermInventoryRead   = "inventory:read"
	PermInventoryModify = "inventory:modify"
	PermOrdersRead      = "orders:read"
	PermOrdersCreate    = "orders:create"
	PermOrdersManage    = "orders:manage"
	PermShipmentsRead   = "shipments:read"
	PermShipmentsManage = "shipments:manage"
	PermSystemRead      = "system:read"
)

const (
	EventTypeUserRegistered     = "UserRegisteredDomainEvent"
	EventTypeUserProfileUpdated = "UserProfileUpdatedDomainEvent"
)

type UserRegisteredDomainEvent struct {
	domain.BaseDomainEvent
	UserID uuid.UUID `json:"userId"`
}

func NewUserRegisteredDomainEvent(userID uuid.UUID, now time.Time) UserRegisteredDomainEvent {
	return UserRegisteredDomainEvent{
		BaseDomainEvent: domain.BaseDomainEvent{
			ID:            uuid.New(),
			OccurredAtUTC: now.UTC(),
			Type:          EventTypeUserRegistered,
		},
		UserID: userID,
	}
}

type UserProfileUpdatedDomainEvent struct {
	domain.BaseDomainEvent
	UserID    uuid.UUID `json:"userId"`
	FirstName string    `json:"firstName"`
	LastName  string    `json:"lastName"`
}

func NewUserProfileUpdatedDomainEvent(userID uuid.UUID, firstName, lastName string, now time.Time) UserProfileUpdatedDomainEvent {
	return UserProfileUpdatedDomainEvent{
		BaseDomainEvent: domain.BaseDomainEvent{
			ID:            uuid.New(),
			OccurredAtUTC: now.UTC(),
			Type:          EventTypeUserProfileUpdated,
		},
		UserID:    userID,
		FirstName: firstName,
		LastName:  lastName,
	}
}

func ErrUserNotFound(id uuid.UUID) domain.Error {
	return domain.NewNotFound("Users.NotFound", fmt.Sprintf("The user with identifier '%s' was not found.", id))
}

var (
	ErrEmailAlreadyInUse  = domain.NewConflict("Users.EmailAlreadyInUse", "The specified email address is already registered.")
	ErrInvalidCredentials = domain.NewProblem("Users.InvalidCredentials", "Invalid email or password.")
	ErrUserDeactivated    = domain.NewProblem("Users.Deactivated", "This user account has been deactivated.")
)

func ErrInvalidRole(roleName string) domain.Error {
	return domain.NewProblem("Users.InvalidRole", fmt.Sprintf("The role '%s' is not recognized.", roleName))
}

// PasswordHasher abstracts PBKDF2 password hashing and verification.
type PasswordHasher interface {
	Hash(password string) (string, error)
	Verify(password, passwordHash string) bool
}

// JWTProvider abstracts HS256 JWT issuance for authenticated sessions.
type JWTProvider interface {
	CreateToken(userID uuid.UUID, identityID, email string, roles []string) (string, error)
}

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
	id := uuid.New()
	hashCopy := passwordHash
	u := &User{
		ID:           id,
		Email:        strings.ToLower(strings.TrimSpace(email)),
		FirstName:    strings.TrimSpace(firstName),
		LastName:     strings.TrimSpace(lastName),
		PasswordHash: &hashCopy,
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
		ID:           uuid.New(),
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

func (u *User) LinkExternalIdentity(identityID string) {
	if strings.TrimSpace(identityID) != "" {
		u.IdentityID = strings.TrimSpace(identityID)
	}
}

func (u *User) UpdateProfile(firstName, lastName string, now time.Time) domain.Result[struct{}] {
	tf := strings.TrimSpace(firstName)
	tl := strings.TrimSpace(lastName)
	if u.FirstName == tf && u.LastName == tl {
		return domain.SuccessUnit()
	}
	u.FirstName = tf
	u.LastName = tl
	u.Raise(NewUserProfileUpdatedDomainEvent(u.ID, u.FirstName, u.LastName, now))
	return domain.SuccessUnit()
}

func (u *User) SetSingleRole(role Role) {
	u.Roles = []Role{role}
}
