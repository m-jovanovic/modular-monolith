package web_test

import (
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
)

func TestQueryReadersRefuseValuesThatDoNotParse(t *testing.T) {
	readers := map[string]func(http.ResponseWriter, url.Values) bool{
		"page":     func(w http.ResponseWriter, q url.Values) bool { _, _, ok := web.PagingFromQuery(w, q); return ok },
		"pageSize": func(w http.ResponseWriter, q url.Values) bool { _, _, ok := web.PagingFromQuery(w, q); return ok },
		"mineOnly": func(w http.ResponseWriter, q url.Values) bool {
			_, ok := web.FlagFromQuery(w, q, "mineOnly")
			return ok
		},
		"productId": func(w http.ResponseWriter, q url.Values) bool {
			_, ok := web.UUIDFromQuery(w, q, "productId")
			return ok
		},
	}
	for name, read := range readers {
		if !read(httptest.NewRecorder(), url.Values{}) || !read(httptest.NewRecorder(), url.Values{name: {""}}) {
			t.Errorf("a missing or empty %s means the default", name)
		}
		rec := httptest.NewRecorder()
		if read(rec, url.Values{name: {"abc"}}) || rec.Code != http.StatusBadRequest {
			t.Errorf("%s=abc must answer 400, got %d", name, rec.Code)
		}
	}
	rec := httptest.NewRecorder()
	web.UUIDFromQuery(rec, url.Values{"productId": {"abc"}}, "productId")
	if !strings.Contains(rec.Body.String(), `"ProductId.Invalid"`) {
		t.Errorf("unexpected body %s", rec.Body)
	}
	if mine, _ := web.FlagFromQuery(httptest.NewRecorder(), url.Values{"mineOnly": {"True"}}, "mineOnly"); !mine {
		t.Error("mineOnly=True must be read as true")
	}
	if id, ok := web.UUIDFromQuery(httptest.NewRecorder(), url.Values{"productId": {"00000000-0000-0000-0000-000000000000"}}, "productId"); !ok || id == nil {
		t.Error("the empty UUID is a filter value, not a missing one")
	}
}
