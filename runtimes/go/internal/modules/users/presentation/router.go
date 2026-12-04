package presentation

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	usersapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/presentation/authentication"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/presentation/users"
)

type Endpoints struct {
	svc      *usersapp.Service
	guard    *presentation.Guard
	authMode string
}

func NewEndpoints(svc *usersapp.Service, guard *presentation.Guard, authMode string) *Endpoints {
	return &Endpoints{
		svc:      svc,
		guard:    guard,
		authMode: authMode,
	}
}

func (e *Endpoints) MapRoutes(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/users/register", authentication.RegisterUserHandler(e.svc, e.authMode))
	mux.HandleFunc("POST /api/users/login", authentication.LoginUserHandler(e.svc, e.authMode))
	mux.HandleFunc("GET /api/users/me", e.guard.RequirePermission(PermUsersRead, users.GetCurrentUserHandler(e.svc)))
	mux.HandleFunc("GET /api/users", e.guard.RequirePermission(PermUsersModify, users.GetUsersHandler(e.svc)))
	mux.HandleFunc("PUT /api/users/me/profile", e.guard.RequirePermission(PermUsersRead, users.UpdateUserProfileHandler(e.svc)))
	mux.HandleFunc("PUT /api/users/{id}/role", e.guard.RequirePermission(PermUsersModify, users.ChangeUserRoleHandler(e.svc)))
}
