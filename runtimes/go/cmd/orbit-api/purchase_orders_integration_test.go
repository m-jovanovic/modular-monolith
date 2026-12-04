package main

import (
	"encoding/json"
	"net/http"
	"testing"

	"github.com/google/uuid"
)

func testSupplierReceiving(t *testing.T, handler http.Handler, token, buyerToken, productID string) {
	t.Helper()
	const base = "/api/inventory/purchase-orders"
	post := func(path string, body any, expected int) []byte {
		t.Helper()
		rec := doJSON(t, handler, http.MethodPost, path, token, body)
		if rec.Code != expected {
			t.Fatalf("POST %s expected %d, got %d: %s", path, expected, rec.Code, rec.Body.String())
		}
		return rec.Body.Bytes()
	}
	open := func() string {
		t.Helper()
		data := post(base, map[string]any{"productId": productID, "supplier": "  Allied Supply  ", "quantity": 5}, http.StatusCreated)
		var result struct {
			ID string `json:"purchaseOrderId"`
		}
		if err := json.Unmarshal(data, &result); err != nil || result.ID == "" {
			t.Fatalf("invalid purchase order ID: %s", data)
		}
		return result.ID
	}
	stock := func() int {
		t.Helper()
		rec := doJSON(t, handler, http.MethodGet, "/api/inventory/stock/"+productID, token, nil)
		var item struct {
			OnHand int `json:"quantityOnHand"`
		}
		if rec.Code != 200 || json.Unmarshal(rec.Body.Bytes(), &item) != nil {
			t.Fatalf("stock query failed: %s", rec.Body)
		}
		return item.OnHand
	}
	if rec := doJSON(t, handler, http.MethodGet, base, buyerToken, nil); rec.Code != http.StatusForbidden {
		t.Fatalf("buyer can see supplier orders: %d", rec.Code)
	}
	post(base, map[string]any{"productId": productID, "supplier": " ", "quantity": 1}, http.StatusBadRequest)
	post(base, map[string]any{"productId": productID, "supplier": "Allied", "quantity": 1000001}, http.StatusBadRequest)
	post(base, map[string]any{"productId": uuid.New(), "supplier": "Allied", "quantity": 1}, http.StatusNotFound)
	post(base+"/"+uuid.NewString()+"/cancel", nil, http.StatusNotFound)
	before := stock()
	id := open()
	receiptPath := base + "/" + id + "/receive"
	post(receiptPath, map[string]any{"quantity": 2, "receiptReference": " "}, http.StatusBadRequest)
	partial := map[string]any{"quantity": 2, "receiptReference": "  ASN-201  "}
	results := make(chan int, 2)
	for range 2 {
		go func() { results <- doJSON(t, handler, http.MethodPost, receiptPath, token, partial).Code }()
	}
	for range 2 {
		if code := <-results; code != http.StatusNoContent {
			t.Fatalf("concurrent receipt returned %d", code)
		}
	}
	post(receiptPath, map[string]any{"quantity": 1, "receiptReference": "ASN-201"}, http.StatusConflict)
	post(receiptPath, map[string]any{"quantity": 4, "receiptReference": "ASN-202"}, http.StatusConflict)
	post(base+"/"+id+"/cancel", nil, http.StatusNoContent)
	post(base+"/"+id+"/cancel", nil, http.StatusNoContent)
	post(receiptPath, partial, http.StatusNoContent)
	post(receiptPath, map[string]any{"quantity": 1, "receiptReference": "ASN-203"}, http.StatusConflict)

	completed := open()
	post(base+"/"+completed+"/receive", map[string]any{"quantity": 5, "receiptReference": "ASN-201"}, http.StatusNoContent)
	post(base+"/"+completed+"/cancel", nil, http.StatusConflict)
	if got := stock(); got != before+7 {
		t.Fatalf("stock after receipts = %d, want %d", got, before+7)
	}

	rec := doJSON(t, handler, http.MethodGet, base, token, nil)
	var orders []struct {
		ID       string `json:"id"`
		Supplier string `json:"supplier"`
		Status   string `json:"status"`
		Received int    `json:"receivedQuantity"`
	}
	if rec.Code != http.StatusOK || json.Unmarshal(rec.Body.Bytes(), &orders) != nil || len(orders) < 2 ||
		orders[0].ID != completed || orders[0].Status != "Received" || orders[1].ID != id ||
		orders[1].Supplier != "Allied Supply" || orders[1].Status != "Cancelled" || orders[1].Received != 2 {
		t.Fatalf("unexpected purchase orders: %s", rec.Body)
	}
}
