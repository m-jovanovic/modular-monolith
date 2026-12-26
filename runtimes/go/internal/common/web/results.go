package web

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

// WriteFailure answers for an unexpected error or a failed Result and reports whether it did. After false the
// caller writes its own success response.
func WriteFailure[T any](w http.ResponseWriter, res domain.Result[T], err error) bool {
	if err != nil {
		WriteUnexpectedError(w, err)
		return true
	}
	if res.IsFailure() {
		WriteProblem(w, res.Error())
		return true
	}
	return false
}

// WriteOK answers 200 with the Result's value, or with its failure.
func WriteOK[T any](w http.ResponseWriter, res domain.Result[T], err error) {
	if !WriteFailure(w, res, err) {
		WriteJSON(w, http.StatusOK, res.Value())
	}
}

// WriteNoContent answers 204, or with the Result's failure.
func WriteNoContent[T any](w http.ResponseWriter, res domain.Result[T], err error) {
	if !WriteFailure(w, res, err) {
		w.WriteHeader(http.StatusNoContent)
	}
}
