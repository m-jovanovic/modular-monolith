package users

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	usersapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/application"
)

type updateProfileRequest struct {
	FirstName string `json:"firstName"`
	LastName  string `json:"lastName"`
}

func UpdateUserProfileHandler(svc *usersapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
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

		res, err := svc.UpdateUserProfile(r.Context(), usersapp.UpdateUserProfileCommand{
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
}
