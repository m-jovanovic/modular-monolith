package features

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

// PermissionService resolves RBAC permissions for the HTTP guard, provisioning
// external OIDC users on first sight when that is enabled.
type PermissionService struct {
	getUserPermissions    *GetUserPermissionsHandler
	provisionExternalUser *ProvisionExternalUserHandler
}

func NewPermissionService(getUserPermissions *GetUserPermissionsHandler, provisionExternalUser *ProvisionExternalUserHandler) *PermissionService {
	return &PermissionService{getUserPermissions: getUserPermissions, provisionExternalUser: provisionExternalUser}
}

func (s *PermissionService) GetUserPermissions(ctx context.Context, identityID string) (domain.Result[application.UserPermissions], error) {
	return s.getUserPermissions.Handle(ctx, GetUserPermissionsQuery{IdentityID: identityID})
}

func (s *PermissionService) GetOrProvisionExternalUser(ctx context.Context, ext application.ExternalIdentity) (domain.Result[application.UserPermissions], error) {
	provisioned, err := s.provisionExternalUser.Handle(ctx, ProvisionExternalUserCommand{
		IdentityID: ext.IdentityID,
		Email:      ext.Email,
		FirstName:  ext.FirstName,
		LastName:   ext.LastName,
	})
	if err != nil {
		return domain.Result[application.UserPermissions]{}, err
	}
	if provisioned.IsFailure() {
		return domain.Failure[application.UserPermissions](provisioned.Error()), nil
	}
	return s.GetUserPermissions(ctx, ext.IdentityID)
}
