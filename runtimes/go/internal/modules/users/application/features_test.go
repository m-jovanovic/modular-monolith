package application_test

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	usersapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

type fixedClock struct{ t time.Time }

func (c fixedClock) NowUTC() time.Time { return c.t }

type memCache struct{ m map[string]any }

func (c *memCache) Get(k string) (any, bool)          { v, ok := c.m[k]; return v, ok }
func (c *memCache) Set(k string, v any, _ time.Duration) { c.m[k] = v }
func (c *memCache) Remove(k string)                   { delete(c.m, k) }

type stubBus struct{ err error }

func (b stubBus) Publish(_ context.Context, _ application.IntegrationEvent) error { return b.err }

type stubHasher struct {
	hashErr error
	verify  bool
}

func (h stubHasher) Hash(pw string) (string, error) { return "HASH-" + pw, h.hashErr }
func (h stubHasher) Verify(_, _ string) bool        { return h.verify }

type stubJWT struct{ err error }

func (j stubJWT) CreateToken(_ uuid.UUID, _, _ string, _ []string) (string, error) {
	return "tok", j.err
}

type fakeUsersStore struct {
	existsErr, getByIDErr, getByEmailErr, getByIdentErr error
	insertErr, saveErr                                  error
	qUserErr, qAllErr, qPermErr                         error

	exists    bool
	user      *usersdomain.User
	userResp  *usersapp.UserResponse
	allUsers  []usersapp.UserResponse
	perms     application.UserPermissions
	permFound bool
}

func (s *fakeUsersStore) ExistsByEmail(context.Context, string) (bool, error) { return s.exists, s.existsErr }
func (s *fakeUsersStore) GetByID(context.Context, uuid.UUID) (*usersdomain.User, error) {
	return s.user, s.getByIDErr
}
func (s *fakeUsersStore) GetByEmail(context.Context, string) (*usersdomain.User, error) {
	return s.user, s.getByEmailErr
}
func (s *fakeUsersStore) GetByIdentityID(context.Context, string) (*usersdomain.User, error) {
	return s.user, s.getByIdentErr
}
func (s *fakeUsersStore) InsertUser(context.Context, *usersdomain.User) error { return s.insertErr }
func (s *fakeUsersStore) SaveUser(context.Context, *usersdomain.User) error   { return s.saveErr }
func (s *fakeUsersStore) QueryUserByID(context.Context, uuid.UUID) (*usersapp.UserResponse, error) {
	return s.userResp, s.qUserErr
}
func (s *fakeUsersStore) QueryAllUsers(context.Context) ([]usersapp.UserResponse, error) {
	return s.allUsers, s.qAllErr
}
func (s *fakeUsersStore) QueryUserPermissions(context.Context, string) (application.UserPermissions, bool, error) {
	return s.perms, s.permFound, s.qPermErr
}

func TestUsersServiceErrorAndEdgeBranches(t *testing.T) {
	ctx := context.Background()
	now := time.Now().UTC()
	boom := errors.New("db error")

	// RegisterUser: invalid role, ExistsByEmail error, Hash error, InsertUser error
	st := &fakeUsersStore{existsErr: boom}
	svc := usersapp.NewService(st, stubHasher{verify: true}, stubJWT{}, fixedClock{now}, &memCache{m: map[string]any{}}, stubBus{})
	validReg := usersapp.RegisterUserCommand{Email: "a@orbit.io", Password: "Password!123", FirstName: "A", LastName: "B"}
	if _, err := svc.RegisterUser(ctx, validReg); !errors.Is(err, boom) {
		t.Fatalf("expected existsErr, got %v", err)
	}
	st.existsErr = nil
	res, err := svc.RegisterUser(ctx, usersapp.RegisterUserCommand{Email: "a@orbit.io", Password: "Password!123", FirstName: "A", LastName: "B", RoleName: "Nope"})
	if err != nil || res.IsSuccess() {
		t.Fatal("expected invalid role failure")
	}
	svcHashErr := usersapp.NewService(st, stubHasher{hashErr: boom}, stubJWT{}, fixedClock{now}, &memCache{m: map[string]any{}}, stubBus{})
	if _, err := svcHashErr.RegisterUser(ctx, validReg); !errors.Is(err, boom) {
		t.Fatalf("expected hashErr, got %v", err)
	}
	st.insertErr = boom
	if _, err := svc.RegisterUser(ctx, validReg); !errors.Is(err, boom) {
		t.Fatalf("expected insertErr, got %v", err)
	}
	st.insertErr = nil

	// ProvisionExternalUser: validation, store errors (GetByIdentityID, GetByEmail, SaveUser, InsertUser)
	if r, _ := svc.ProvisionExternalUser(ctx, usersapp.ProvisionExternalUserCommand{IdentityID: "", Email: "a@b.io"}); r.IsSuccess() {
		t.Fatal("expected empty identity validation failure")
	}
	if r, _ := svc.ProvisionExternalUser(ctx, usersapp.ProvisionExternalUserCommand{IdentityID: "id1", Email: ""}); r.IsSuccess() {
		t.Fatal("expected empty email validation failure")
	}
	st.getByIdentErr = boom
	if _, err := svc.ProvisionExternalUser(ctx, usersapp.ProvisionExternalUserCommand{IdentityID: "id1", Email: "a@b.io"}); !errors.Is(err, boom) {
		t.Fatal("expected getByIdentErr")
	}
	st.getByIdentErr = nil
	st.getByEmailErr = boom
	if _, err := svc.ProvisionExternalUser(ctx, usersapp.ProvisionExternalUserCommand{IdentityID: "id1", Email: "a@b.io"}); !errors.Is(err, boom) {
		t.Fatal("expected getByEmailErr")
	}
	st.getByEmailErr = nil
	st.insertErr = boom
	if _, err := svc.ProvisionExternalUser(ctx, usersapp.ProvisionExternalUserCommand{IdentityID: "id1", Email: "a@b.io"}); !errors.Is(err, boom) {
		t.Fatal("expected insertErr")
	}
	st.insertErr = nil

	// LoginUser: validation, store error, deactivated user, jwt error, query permissions error
	if r, _ := svc.LoginUser(ctx, usersapp.LoginUserCommand{Email: "bad", Password: ""}); r.IsSuccess() {
		t.Fatal("expected login validation failure")
	}
	st.getByEmailErr = boom
	if _, err := svc.LoginUser(ctx, usersapp.LoginUserCommand{Email: "a@b.io", Password: "pw"}); !errors.Is(err, boom) {
		t.Fatal("expected getByEmailErr")
	}
	st.getByEmailErr = nil

	pw := "HASH"
	st.user = &usersdomain.User{ID: uuid.New(), Email: "a@b.io", PasswordHash: &pw, IsActive: false, Roles: []usersdomain.Role{usersdomain.RoleCustomer}}
	if r, err := svc.LoginUser(ctx, usersapp.LoginUserCommand{Email: "a@b.io", Password: "pw"}); err != nil || r.IsSuccess() {
		t.Fatal("expected deactivated user failure")
	}
	st.user.IsActive = true
	svcJWTErr := usersapp.NewService(st, stubHasher{verify: true}, stubJWT{err: boom}, fixedClock{now}, &memCache{m: map[string]any{}}, stubBus{})
	if _, err := svcJWTErr.LoginUser(ctx, usersapp.LoginUserCommand{Email: "a@b.io", Password: "pw"}); !errors.Is(err, boom) {
		t.Fatal("expected jwt error")
	}
	st.qPermErr = boom
	if _, err := svc.LoginUser(ctx, usersapp.LoginUserCommand{Email: "a@b.io", Password: "pw"}); !errors.Is(err, boom) {
		t.Fatal("expected query permissions error")
	}
	st.qPermErr = nil

	// UpdateUserProfile: nil UUID, GetByID error, user not found, SaveUser error
	if r, _ := svc.UpdateUserProfile(ctx, usersapp.UpdateUserProfileCommand{}); r.IsSuccess() {
		t.Fatal("expected validation failure")
	}
	st.getByIDErr = boom
	if _, err := svc.UpdateUserProfile(ctx, usersapp.UpdateUserProfileCommand{UserID: uuid.New(), FirstName: "A", LastName: "B"}); !errors.Is(err, boom) {
		t.Fatal("expected getByIDErr")
	}
	st.getByIDErr = nil
	st.user = nil
	if r, err := svc.UpdateUserProfile(ctx, usersapp.UpdateUserProfileCommand{UserID: uuid.New(), FirstName: "A", LastName: "B"}); err != nil || r.IsSuccess() {
		t.Fatal("expected not found")
	}
	st.user = &usersdomain.User{ID: uuid.New(), FirstName: "Old", LastName: "Name"}
	st.saveErr = boom
	if _, err := svc.UpdateUserProfile(ctx, usersapp.UpdateUserProfileCommand{UserID: st.user.ID, FirstName: "New", LastName: "Name"}); !errors.Is(err, boom) {
		t.Fatal("expected saveErr")
	}
	st.saveErr = nil

	// ChangeUserRole: validation, GetByID error, SaveUser error
	if r, _ := svc.ChangeUserRole(ctx, usersapp.ChangeUserRoleCommand{}); r.IsSuccess() {
		t.Fatal("expected validation failure")
	}
	st.getByIDErr = boom
	if _, err := svc.ChangeUserRole(ctx, usersapp.ChangeUserRoleCommand{UserID: uuid.New(), RoleName: "Admin"}); !errors.Is(err, boom) {
		t.Fatal("expected getByIDErr")
	}
	st.getByIDErr = nil
	st.saveErr = boom
	if _, err := svc.ChangeUserRole(ctx, usersapp.ChangeUserRoleCommand{UserID: st.user.ID, RoleName: "Admin"}); !errors.Is(err, boom) {
		t.Fatal("expected saveErr")
	}
	st.saveErr = nil

	// GetUser / GetUsers / GetUserPermissions / HandleUserRegisteredDomainEvent errors & nil list
	st.qUserErr = boom
	if _, err := svc.GetUser(ctx, uuid.New()); !errors.Is(err, boom) {
		t.Fatal("expected qUserErr")
	}
	if err := svc.HandleUserRegisteredDomainEvent(ctx, usersdomain.NewUserRegisteredDomainEvent(uuid.New(), now)); !errors.Is(err, boom) {
		t.Fatal("expected qUserErr in HandleUserRegisteredDomainEvent")
	}
	st.qUserErr = nil
	st.userResp = nil
	if r, _ := svc.GetUser(ctx, uuid.New()); r.IsSuccess() {
		t.Fatal("expected user not found")
	}
	if err := svc.HandleUserRegisteredDomainEvent(ctx, usersdomain.NewUserRegisteredDomainEvent(uuid.New(), now)); err == nil {
		t.Fatal("expected error when user not found in domain event handler")
	}
	st.userResp = &usersapp.UserResponse{ID: "not-a-uuid"}
	if err := svc.HandleUserRegisteredDomainEvent(ctx, usersdomain.NewUserRegisteredDomainEvent(uuid.New(), now)); err == nil {
		t.Fatal("expected uuid parse error")
	}

	st.qAllErr = boom
	if _, err := svc.GetUsers(ctx); !errors.Is(err, boom) {
		t.Fatal("expected qAllErr")
	}
	st.qAllErr = nil
	st.allUsers = nil
	if r, err := svc.GetUsers(ctx); err != nil || r.Value() == nil {
		t.Fatal("expected non-nil empty slice from GetUsers")
	}

	st.qPermErr = boom
	if _, err := svc.GetUserPermissions(ctx, "id"); !errors.Is(err, boom) {
		t.Fatal("expected qPermErr")
	}
	st.qPermErr = nil
	st.permFound = false
	if r, err := svc.GetUserPermissions(ctx, "missing"); err != nil || r.IsSuccess() {
		t.Fatal("expected not found permissions")
	}
}
