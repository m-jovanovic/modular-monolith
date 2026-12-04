package users

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	usersapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application"
)

func GetCurrentUserHandler(svc *usersapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		principal, ok := presentation.PrincipalFromContext(r.Context())
		if !ok {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}

		res, err := svc.GetUser(r.Context(), principal.UserID)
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
