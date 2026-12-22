package features

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/database"
)

// PermissionService resolves RBAC permissions for the HTTP guard, provisioning
// external OIDC users on first sight when that is enabled.
type PermissionService struct {
	getUserPermissions    *GetUserPermissionsHandler
	provisionExternalUser *ProvisionExternalUserHandler
	db                    *database.DB
}

func NewPermissionService(
	getUserPermissions *GetUserPermissionsHandler,
	provisionExternalUser *ProvisionExternalUserHandler,
	db *database.DB,
) *PermissionService {
	return &PermissionService{getUserPermissions: getUserPermissions, provisionExternalUser: provisionExternalUser, db: db}
}

func (s *PermissionService) GetUserPermissions(ctx context.Context, identityID string) (domain.Result[auth.UserPermissions], error) {
	return s.getUserPermissions.Handle(ctx, GetUserPermissionsQuery{IdentityID: identityID})
}

// AdminExists tells whether any active user has the Admin role.
func (s *PermissionService) AdminExists(ctx context.Context) (bool, error) {
	return s.db.AdminExists(ctx)
}

func (s *PermissionService) GetOrProvisionExternalUser(ctx context.Context, ext auth.ExternalIdentity) (domain.Result[auth.UserPermissions], error) {
	provisioned, err := s.provisionExternalUser.Handle(ctx, ProvisionExternalUserCommand{
		IdentityID: ext.IdentityID,
		Email:      ext.Email,
		FirstName:  ext.FirstName,
		LastName:   ext.LastName,
		FirstAdmin: ext.FirstAdmin,
	})
	if err != nil {
		return domain.Result[auth.UserPermissions]{}, err
	}
	if provisioned.IsFailure() {
		return domain.Failure[auth.UserPermissions](provisioned.Error()), nil
	}
	return s.GetUserPermissions(ctx, ext.IdentityID)
}
