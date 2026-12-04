package orders

import (
	"net/http"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	ordapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application"
)

type orderLineInput struct {
	ProductID string `json:"productId"`
	Quantity  int    `json:"quantity"`
}

type placeOrderRequest struct {
	RecipientName      *string          `json:"recipientName"`
	ShippingStreet     string           `json:"shippingStreet"`
	ShippingCity       string           `json:"shippingCity"`
	ShippingCountry    string           `json:"shippingCountry"`
	ShippingPostalCode string           `json:"shippingPostalCode"`
	Items              []orderLineInput `json:"items"`
}

func PlaceOrderHandler(svc *ordapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		principal, ok := presentation.PrincipalFromContext(r.Context())
		if !ok {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}

		var req placeOrderRequest
		if verr, ok := presentation.DecodeJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}

		lines := make([]ordapp.PlaceOrderLineRequest, 0, len(req.Items))
		for _, i := range req.Items {
			pid, _ := uuid.Parse(strings.TrimSpace(i.ProductID))
			lines = append(lines, ordapp.PlaceOrderLineRequest{
				ProductID: pid,
				Quantity:  i.Quantity,
			})
		}

		recipient := ""
		if req.RecipientName != nil {
			recipient = *req.RecipientName
		}

		res, err := svc.PlaceOrder(r.Context(), ordapp.PlaceOrderCommand{
			CustomerID:         principal.UserID,
			FallbackEmail:      principal.Email,
			RecipientName:      recipient,
			ShippingStreet:     req.ShippingStreet,
			ShippingCity:       req.ShippingCity,
			ShippingCountry:    req.ShippingCountry,
			ShippingPostalCode: req.ShippingPostalCode,
			Items:              lines,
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
		w.Header().Set("Location", "/api/orders/"+idStr)
		presentation.WriteJSON(w, http.StatusCreated, map[string]string{"orderId": idStr})
	}
}
