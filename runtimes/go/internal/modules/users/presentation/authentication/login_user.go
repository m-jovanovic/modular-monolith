package authentication

import (
	"net/http"
	"strings"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	usersapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application"
)

type loginRequest struct {
	Email    string `json:"email"`
	Password string `json:"password"`
}

func LoginUserHandler(svc *usersapp.Service, authMode string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if strings.EqualFold(authMode, "Oidc") {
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

		res, err := svc.LoginUser(r.Context(), usersapp.LoginUserCommand{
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
}
