package core

import (
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

type lineFunc func(string)

func (f lineFunc) OnLine(s string) { f(s) }

func TestPost(t *testing.T) {
	gone := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/ask":
			body, _ := io.ReadAll(r.Body)
			fmt.Fprintf(w, "%s %s %s\n\n", r.Method, r.Header.Get("Content-Type"), body)
			w.(http.Flusher).Flush()
			fmt.Fprint(w, "末行没有换行")
		case "/slow":
			fmt.Fprintln(w, "第一行")
			w.(http.Flusher).Flush()
			<-r.Context().Done()
			close(gone)
		default:
			w.WriteHeader(403)
			fmt.Fprint(w, `{"error":"不让进"}`)
		}
	}))
	defer srv.Close()
	e, err := NewEngine(t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer e.Close()

	var got []string
	if err := e.Post(srv.URL+"/ask", "text/plain", []byte("你好"), lineFunc(func(s string) { got = append(got, s) })); err != nil {
		t.Fatal(err)
	}
	if want := "POST text/plain 你好|末行没有换行"; strings.Join(got, "|") != want {
		t.Fatalf("得到 %q，要 %q", strings.Join(got, "|"), want)
	}
	if err := e.Post(srv.URL+"/no", "text/plain", nil, lineFunc(func(string) {})); err == nil || err.Error() != "不让进" {
		t.Fatalf("应该用对方说的错误，得到 %v", err)
	}
	// 收到第一行后取消：马上返回，对方也知道断了
	err = e.Post(srv.URL+"/slow", "text/plain", nil, lineFunc(func(string) { e.CancelPost() }))
	if err != errFetchCanceled {
		t.Fatalf("应该是已取消，得到 %v", err)
	}
	select {
	case <-gone:
	case <-time.After(5 * time.Second):
		t.Fatal("取消后对方还连着")
	}
}
