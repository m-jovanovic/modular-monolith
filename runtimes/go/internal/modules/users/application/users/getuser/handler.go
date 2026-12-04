package getuser

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

type Reader interface {
	QueryUserByID(ctx context.Context, id uuid.UUID) (*UserResponse, error)
}

type Handler struct {
	reader Reader
}

func NewHandler(reader Reader) *Handler {
	return &Handler{reader: reader}
}

func (h *Handler) Handle(ctx context.Context, query Query) (domain.Result[UserResponse], error) {
	resp, err := h.reader.QueryUserByID(ctx, query.UserID)
	if err != nil {
		return domain.Result[UserResponse]{}, err
	}
	if resp == nil {
		return domain.Failure[UserResponse](usersdomain.ErrUserNotFound(query.UserID)), nil
	}
	return domain.Success(*resp), nil
}
