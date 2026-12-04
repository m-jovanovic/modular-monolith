package application

import (
	"context"
	"fmt"
	"sort"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
	usersie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/integrationevents"
)

type UserResponse struct {
	ID           string   `json:"id"`
	Email        string   `json:"email"`
	FirstName    string   `json:"firstName"`
	LastName     string   `json:"lastName"`
	IsActive     bool     `json:"isActive"`
	CreatedAtUTC string   `json:"createdAtUtc"`
	Roles        []string `json:"roles"`
}

type AuthTokenResponse struct {
	AccessToken string   `json:"accessToken"`
	UserID      string   `json:"userId"`
	Email       string   `json:"email"`
	FirstName   string   `json:"firstName"`
	LastName    string   `json:"lastName"`
	Roles       []string `json:"roles"`
	Permissions []string `json:"permissions"`
}

// Store abstracts transactional write persistence + read projections in the users schema.
type Store interface {
	ExistsByEmail(ctx context.Context, email string) (bool, error)
	GetByID(ctx context.Context, id uuid.UUID) (*usersdomain.User, error)
	GetByEmail(ctx context.Context, email string) (*usersdomain.User, error)
	GetByIdentityID(ctx context.Context, identityID string) (*usersdomain.User, error)
	InsertUser(ctx context.Context, user *usersdomain.User) error
	SaveUser(ctx context.Context, user *usersdomain.User) error

	QueryUserByID(ctx context.Context, id uuid.UUID) (*UserResponse, error)
	QueryAllUsers(ctx context.Context) ([]UserResponse, error)
	QueryUserPermissions(ctx context.Context, identityID string) (application.UserPermissions, bool, error)
}

type Service struct {
	store          Store
	passwordHasher usersdomain.PasswordHasher
	jwtProvider    usersdomain.JWTProvider
	clock          application.Clock
	cache          application.Cache
	eventBus       application.EventBus
}

func NewService(
	store Store,
	passwordHasher usersdomain.PasswordHasher,
	jwtProvider usersdomain.JWTProvider,
	clock application.Clock,
	cache application.Cache,
	eventBus application.EventBus,
) *Service {
	return &Service{
		store:          store,
		passwordHasher: passwordHasher,
		jwtProvider:    jwtProvider,
		clock:          clock,
		cache:          cache,
		eventBus:       eventBus,
	}
}

type RegisterUserCommand struct {
	Email     string
	Password  string
	FirstName string
	LastName  string
	RoleName  string
}

func validateEmailBasic(email string) bool {
	trimmed := strings.TrimSpace(email)
	at := strings.IndexByte(trimmed, '@')
	return at > 0 && at < len(trimmed)-1 && !strings.ContainsAny(trimmed, " \t\r\n")
}

func (s *Service) RegisterUser(ctx context.Context, cmd RegisterUserCommand) (domain.Result[uuid.UUID], error) {
	var verrs []domain.Error
	if !validateEmailBasic(cmd.Email) || len(strings.TrimSpace(cmd.Email)) > 256 {
		verrs = append(verrs, domain.NewValidationFieldError("Email.Invalid", "A valid email address up to 256 characters is required."))
	}
	if len(cmd.Password) < 8 || len(cmd.Password) > 128 {
		verrs = append(verrs, domain.NewValidationFieldError("Password.Invalid", "Password must be between 8 and 128 characters."))
	}
	if strings.TrimSpace(cmd.FirstName) == "" || len(strings.TrimSpace(cmd.FirstName)) > 100 {
		verrs = append(verrs, domain.NewValidationFieldError("FirstName.Invalid", "First name is required and must not exceed 100 characters."))
	}
	if strings.TrimSpace(cmd.LastName) == "" || len(strings.TrimSpace(cmd.LastName)) > 100 {
		verrs = append(verrs, domain.NewValidationFieldError("LastName.Invalid", "Last name is required and must not exceed 100 characters."))
	}
	if len(verrs) > 0 {
		return domain.Failure[uuid.UUID](domain.NewValidation(verrs...)), nil
	}

	normalizedEmail := strings.ToLower(strings.TrimSpace(cmd.Email))
	exists, err := s.store.ExistsByEmail(ctx, normalizedEmail)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	if exists {
		return domain.Failure[uuid.UUID](usersdomain.ErrEmailAlreadyInUse), nil
	}

	targetRole := usersdomain.RoleCustomer
	if strings.TrimSpace(cmd.RoleName) != "" {
		r, ok := usersdomain.RoleFromName(cmd.RoleName)
		if !ok {
			return domain.Failure[uuid.UUID](usersdomain.ErrInvalidRole(cmd.RoleName)), nil
		}
		targetRole = r
	}

	hash, err := s.passwordHasher.Hash(cmd.Password)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}

	created := usersdomain.CreateUser(normalizedEmail, cmd.FirstName, cmd.LastName, hash, targetRole, s.clock.NowUTC())
	if created.IsFailure() {
		return domain.Failure[uuid.UUID](created.Error()), nil
	}

	if err := s.store.InsertUser(ctx, created.Value()); err != nil {
		return domain.Result[uuid.UUID]{}, err
	}

	return domain.Success(created.Value().ID), nil
}

type ProvisionExternalUserCommand struct {
	IdentityID string
	Email      string
	FirstName  string
	LastName   string
}

func (s *Service) ProvisionExternalUser(ctx context.Context, cmd ProvisionExternalUserCommand) (domain.Result[uuid.UUID], error) {
	if strings.TrimSpace(cmd.IdentityID) == "" || len(strings.TrimSpace(cmd.IdentityID)) > 128 {
		return domain.Failure[uuid.UUID](domain.NewValidation(
			domain.NewValidationFieldError("IdentityId.Invalid", "IdentityId is required."),
		)), nil
	}
	if strings.TrimSpace(cmd.Email) == "" || len(strings.TrimSpace(cmd.Email)) > 256 {
		return domain.Failure[uuid.UUID](domain.NewValidation(
			domain.NewValidationFieldError("Email.Invalid", "Email is required."),
		)), nil
	}

	byIdentity, err := s.store.GetByIdentityID(ctx, strings.TrimSpace(cmd.IdentityID))
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	if byIdentity != nil {
		return domain.Success(byIdentity.ID), nil
	}

	normalizedEmail := strings.ToLower(strings.TrimSpace(cmd.Email))
	byEmail, err := s.store.GetByEmail(ctx, normalizedEmail)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	if byEmail != nil {
		byEmail.LinkExternalIdentity(cmd.IdentityID)
		if err := s.store.SaveUser(ctx, byEmail); err != nil {
			return domain.Result[uuid.UUID]{}, err
		}
		return domain.Success(byEmail.ID), nil
	}

	created := usersdomain.CreateUserFromExternalIdentity(
		cmd.IdentityID,
		normalizedEmail,
		cmd.FirstName,
		cmd.LastName,
		usersdomain.RoleCustomer,
		s.clock.NowUTC(),
	)
	if created.IsFailure() {
		return domain.Failure[uuid.UUID](created.Error()), nil
	}
	if err := s.store.InsertUser(ctx, created.Value()); err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	return domain.Success(created.Value().ID), nil
}

type LoginUserCommand struct {
	Email    string
	Password string
}

func (s *Service) LoginUser(ctx context.Context, cmd LoginUserCommand) (domain.Result[AuthTokenResponse], error) {
	var verrs []domain.Error
	if !validateEmailBasic(cmd.Email) {
		verrs = append(verrs, domain.NewValidationFieldError("Email.Invalid", "A valid email address is required."))
	}
	if cmd.Password == "" {
		verrs = append(verrs, domain.NewValidationFieldError("Password.Required", "Password is required."))
	}
	if len(verrs) > 0 {
		return domain.Failure[AuthTokenResponse](domain.NewValidation(verrs...)), nil
	}

	normalizedEmail := strings.ToLower(strings.TrimSpace(cmd.Email))
	user, err := s.store.GetByEmail(ctx, normalizedEmail)
	if err != nil {
		return domain.Result[AuthTokenResponse]{}, err
	}
	const dummyArgon2idHash = "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$ZQGE5cINHkJEr8WLJJ+pZuuJIGyZXKzd6vwppSnqIYE"
	if user == nil || user.PasswordHash == nil || *user.PasswordHash == "" {
		_ = s.passwordHasher.Verify(cmd.Password, dummyArgon2idHash)
		return domain.Failure[AuthTokenResponse](usersdomain.ErrInvalidCredentials), nil
	}
	if !s.passwordHasher.Verify(cmd.Password, *user.PasswordHash) {
		return domain.Failure[AuthTokenResponse](usersdomain.ErrInvalidCredentials), nil
	}
	if !user.IsActive {
		return domain.Failure[AuthTokenResponse](usersdomain.ErrUserDeactivated), nil
	}
	if !strings.HasPrefix(*user.PasswordHash, "$argon2id$") {
		if upgraded, hashErr := s.passwordHasher.Hash(cmd.Password); hashErr == nil {
			user.PasswordHash = &upgraded
			if saveErr := s.store.SaveUser(ctx, user); saveErr != nil {
				return domain.Result[AuthTokenResponse]{}, saveErr
			}
		}
	}

	roles := make([]string, 0, len(user.Roles))
	for _, r := range user.Roles {
		roles = append(roles, string(r))
	}
	sort.Strings(roles)

	token, err := s.jwtProvider.CreateToken(user.ID, user.IdentityID, user.Email, roles)
	if err != nil {
		return domain.Result[AuthTokenResponse]{}, err
	}

	permsRes, found, err := s.store.QueryUserPermissions(ctx, user.IdentityID)
	if err != nil {
		return domain.Result[AuthTokenResponse]{}, err
	}
	perms := make([]string, 0)
	if found {
		for p := range permsRes.Permissions {
			perms = append(perms, p)
		}
		sort.Strings(perms)
	}

	return domain.Success(AuthTokenResponse{
		AccessToken: token,
		UserID:      user.ID.String(),
		Email:       user.Email,
		FirstName:   user.FirstName,
		LastName:    user.LastName,
		Roles:       roles,
		Permissions: perms,
	}), nil
}

type UpdateUserProfileCommand struct {
	UserID    uuid.UUID
	FirstName string
	LastName  string
}

func (s *Service) UpdateUserProfile(ctx context.Context, cmd UpdateUserProfileCommand) (domain.Result[struct{}], error) {
	var verrs []domain.Error
	if cmd.UserID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("UserId.Invalid", "UserId is required."))
	}
	if strings.TrimSpace(cmd.FirstName) == "" || len(strings.TrimSpace(cmd.FirstName)) > 100 {
		verrs = append(verrs, domain.NewValidationFieldError("FirstName.Invalid", "FirstName is required and must not exceed 100 characters."))
	}
	if strings.TrimSpace(cmd.LastName) == "" || len(strings.TrimSpace(cmd.LastName)) > 100 {
		verrs = append(verrs, domain.NewValidationFieldError("LastName.Invalid", "LastName is required and must not exceed 100 characters."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	user, err := s.store.GetByID(ctx, cmd.UserID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if user == nil {
		return domain.FailureUnit(usersdomain.ErrUserNotFound(cmd.UserID)), nil
	}

	res := user.UpdateProfile(cmd.FirstName, cmd.LastName, s.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := s.store.SaveUser(ctx, user); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

type ChangeUserRoleCommand struct {
	UserID   uuid.UUID
	RoleName string
}

func (s *Service) ChangeUserRole(ctx context.Context, cmd ChangeUserRoleCommand) (domain.Result[struct{}], error) {
	var verrs []domain.Error
	if cmd.UserID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("UserId.Invalid", "UserId is required."))
	}
	if strings.TrimSpace(cmd.RoleName) == "" || len(strings.TrimSpace(cmd.RoleName)) > 50 {
		verrs = append(verrs, domain.NewValidationFieldError("RoleName.Invalid", "RoleName is required and must not exceed 50 characters."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	role, ok := usersdomain.RoleFromName(cmd.RoleName)
	if !ok {
		return domain.FailureUnit(usersdomain.ErrInvalidRole(cmd.RoleName)), nil
	}

	user, err := s.store.GetByID(ctx, cmd.UserID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if user == nil {
		return domain.FailureUnit(usersdomain.ErrUserNotFound(cmd.UserID)), nil
	}

	user.SetSingleRole(role)
	if err := s.store.SaveUser(ctx, user); err != nil {
		return domain.Result[struct{}]{}, err
	}

	s.cache.Remove("auth:permissions:" + user.IdentityID)
	return domain.SuccessUnit(), nil
}

func (s *Service) GetUser(ctx context.Context, userID uuid.UUID) (domain.Result[UserResponse], error) {
	resp, err := s.store.QueryUserByID(ctx, userID)
	if err != nil {
		return domain.Result[UserResponse]{}, err
	}
	if resp == nil {
		return domain.Failure[UserResponse](usersdomain.ErrUserNotFound(userID)), nil
	}
	return domain.Success(*resp), nil
}

func (s *Service) GetUsers(ctx context.Context) (domain.Result[[]UserResponse], error) {
	list, err := s.store.QueryAllUsers(ctx)
	if err != nil {
		return domain.Result[[]UserResponse]{}, err
	}
	if list == nil {
		list = make([]UserResponse, 0)
	}
	return domain.Success(list), nil
}

func (s *Service) GetUserPermissions(ctx context.Context, identityID string) (domain.Result[application.UserPermissions], error) {
	perms, found, err := s.store.QueryUserPermissions(ctx, identityID)
	if err != nil {
		return domain.Result[application.UserPermissions]{}, err
	}
	if !found {
		return domain.Failure[application.UserPermissions](
			domain.NewNotFound("Users.PermissionsNotFound", fmt.Sprintf("No active permissions found for identity '%s'.", identityID)),
		), nil
	}
	return domain.Success(perms), nil
}

// HandleUserRegisteredDomainEvent publishes UserRegisteredIntegrationEvent to the EventBus.
func (s *Service) HandleUserRegisteredDomainEvent(ctx context.Context, evt usersdomain.UserRegisteredDomainEvent) error {
	userRes, err := s.GetUser(ctx, evt.UserID)
	if err != nil {
		return err
	}
	if userRes.IsFailure() {
		return fmt.Errorf("user not found while dispatching UserRegisteredDomainEvent: %s", userRes.Error().Error())
	}
	u := userRes.Value()
	uid, err := uuid.Parse(u.ID)
	if err != nil {
		return err
	}
	return s.eventBus.Publish(ctx, usersie.UserRegisteredIntegrationEvent{
		ID:            evt.ID,
		OccurredAtUTC: evt.OccurredAtUTC,
		UserID:        uid,
		Email:         u.Email,
		FirstName:     u.FirstName,
		LastName:      u.LastName,
	})
}

// HandleUserProfileUpdatedDomainEvent publishes UserProfileUpdatedIntegrationEvent to the EventBus.
func (s *Service) HandleUserProfileUpdatedDomainEvent(ctx context.Context, evt usersdomain.UserProfileUpdatedDomainEvent) error {
	return s.eventBus.Publish(ctx, usersie.UserProfileUpdatedIntegrationEvent{
		ID:            evt.ID,
		OccurredAtUTC: evt.OccurredAtUTC,
		UserID:        evt.UserID,
		FirstName:     evt.FirstName,
		LastName:      evt.LastName,
	})
}
