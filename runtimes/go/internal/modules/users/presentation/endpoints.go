package presentation

import (
	"net/http"
	"strings"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	usersapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application"
)

const (
	permUsersRead   = "users:read"
	permUsersModify = "users:modify"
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
	mux.HandleFunc("POST /api/users/register", e.handleRegister)
	mux.HandleFunc("POST /api/users/login", e.handleLogin)
	mux.HandleFunc("GET /api/users/me", e.guard.RequirePermission(permUsersRead, e.handleGetMe))
	mux.HandleFunc("GET /api/users", e.guard.RequirePermission(permUsersModify, e.handleGetUsers))
	mux.HandleFunc("PUT /api/users/me/profile", e.guard.RequirePermission(permUsersRead, e.handleUpdateProfile))
	mux.HandleFunc("PUT /api/users/{id}/role", e.guard.RequirePermission(permUsersModify, e.handleChangeRole))
}

type registerRequest struct {
	Email     string `json:"email"`
	Password  string `json:"password"`
	FirstName string `json:"firstName"`
	LastName  string `json:"lastName"`
}

func (e *Endpoints) handleRegister(w http.ResponseWriter, r *http.Request) {
	if strings.EqualFold(e.authMode, "Oidc") {
		presentation.WriteProblem(w, domain.NewProblem(
			"Users.LocalAuthDisabled",
			"Local password registration is disabled when Authentication:Mode is set to 'Oidc'. Authenticate via your configured Identity Provider.",
		))
		return
	}

	var req registerRequest
	if verr, ok := presentation.DecodeJSON(r, &req); !ok {
		presentation.WriteProblem(w, verr)
		return
	}

	res, err := e.svc.RegisterUser(r.Context(), usersapp.RegisterUserCommand{
		Email:     req.Email,
		Password:  req.Password,
		FirstName: req.FirstName,
		LastName:  req.LastName,
	})
	if err != nil {
		presentation.WriteUnexpectedError(w, err)
		return
	}
	if res.IsFailure() {
		presentation.WriteProblem(w, res.Error())
		return
	}

	idStr := res.Value().String()
	w.Header().Set("Location", "/api/users/"+idStr)
	presentation.WriteJSON(w, http.StatusCreated, map[string]string{"userId": idStr})
}

type loginRequest struct {
	Email    string `json:"email"`
	Password string `json:"password"`
}

func (e *Endpoints) handleLogin(w http.ResponseWriter, r *http.Request) {
	if strings.EqualFold(e.authMode, "Oidc") {
		presentation.WriteProblem(w, domain.NewProblem(
			"Users.LocalAuthDisabled",
			"Local password login is disabled when Authentication:Mode is set to 'Oidc'. Obtain a bearer token from your configured Identity Provider.",
		))
		return
	}

	var req loginRequest
	if verr, ok := presentation.DecodeJSON(r, &req); !ok {
		presentation.WriteProblem(w, verr)
		return
	}

	res, err := e.svc.LoginUser(r.Context(), usersapp.LoginUserCommand{
		Email:    req.Email,
		Password: req.Password,
	})
	if err != nil {
		presentation.WriteUnexpectedError(w, err)
		return
	}
	if res.IsFailure() {
		presentation.WriteProblem(w, res.Error())
		return
	}

	presentation.WriteJSON(w, http.StatusOK, res.Value())
}

func (e *Endpoints) handleGetMe(w http.ResponseWriter, r *http.Request) {
	principal, ok := presentation.PrincipalFromContext(r.Context())
	if !ok {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}

	res, err := e.svc.GetUser(r.Context(), principal.UserID)
	if err != nil {
		presentation.WriteUnexpectedError(w, err)
		return
	}
	if res.IsFailure() {
		presentation.WriteProblem(w, res.Error())
		return
	}
	presentation.WriteJSON(w, http.StatusOK, res.Value())
}

func (e *Endpoints) handleGetUsers(w http.ResponseWriter, r *http.Request) {
	res, err := e.svc.GetUsers(r.Context())
	if err != nil {
		presentation.WriteUnexpectedError(w, err)
		return
	}
	if res.IsFailure() {
		presentation.WriteProblem(w, res.Error())
		return
	}
	presentation.WriteJSON(w, http.StatusOK, res.Value())
}

type updateProfileRequest struct {
	FirstName string `json:"firstName"`
	LastName  string `json:"lastName"`
}

func (e *Endpoints) handleUpdateProfile(w http.ResponseWriter, r *http.Request) {
	principal, ok := presentation.PrincipalFromContext(r.Context())
	if !ok {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}

	var req updateProfileRequest
	if verr, ok := presentation.DecodeJSON(r, &req); !ok {
		presentation.WriteProblem(w, verr)
		return
	}

	res, err := e.svc.UpdateUserProfile(r.Context(), usersapp.UpdateUserProfileCommand{
		UserID:    principal.UserID,
		FirstName: req.FirstName,
		LastName:  req.LastName,
	})
	if err != nil {
		presentation.WriteUnexpectedError(w, err)
		return
	}
	if res.IsFailure() {
		presentation.WriteProblem(w, res.Error())
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

type changeRoleRequest struct {
	RoleName string `json:"roleName"`
}

func (e *Endpoints) handleChangeRole(w http.ResponseWriter, r *http.Request) {
	id, ok := presentation.ParsePathUUID(w, r, "id")
	if !ok {
		return
	}

	var req changeRoleRequest
	if verr, ok := presentation.DecodeJSON(r, &req); !ok {
		presentation.WriteProblem(w, verr)
		return
	}

	res, err := e.svc.ChangeUserRole(r.Context(), usersapp.ChangeUserRoleCommand{
		UserID:   id,
		RoleName: req.RoleName,
	})
	if err != nil {
		presentation.WriteUnexpectedError(w, err)
		return
	}
	if res.IsFailure() {
		presentation.WriteProblem(w, res.Error())
		return
	}
	w.WriteHeader(http.StatusNoContent)
}
