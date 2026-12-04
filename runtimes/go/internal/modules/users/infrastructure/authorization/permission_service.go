package authorization

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	usersapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application"
)

// PermissionServiceAdapter exposes Users module permission lookups + OIDC JIT provisioning via common/application.PermissionService.
type PermissionServiceAdapter struct {
	svc *usersapp.Service
}

func NewPermissionServiceAdapter(svc *usersapp.Service) *PermissionServiceAdapter {
	return &PermissionServiceAdapter{svc: svc}
}

func (a *PermissionServiceAdapter) GetUserPermissions(ctx context.Context, identityID string) (domain.Result[application.UserPermissions], error) {
	return a.svc.GetUserPermissions(ctx, identityID)
}

func (a *PermissionServiceAdapter) GetOrProvisionExternalUser(ctx context.Context, ext application.ExternalIdentity) (domain.Result[application.UserPermissions], error) {
	provRes, err := a.svc.ProvisionExternalUser(ctx, usersapp.ProvisionExternalUserCommand{
		IdentityID: ext.IdentityID,
		Email:      ext.Email,
		FirstName:  ext.FirstName,
		LastName:   ext.LastName,
	})
	if err != nil {
		return domain.Result[application.UserPermissions]{}, err
	}
	if provRes.IsFailure() {
		return domain.Failure[application.UserPermissions](provRes.Error()), nil
	}
	return a.svc.GetUserPermissions(ctx, ext.IdentityID)
}
