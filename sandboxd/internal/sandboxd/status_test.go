package sandboxd_test

import (
	"net/http"
	"testing"
	"time"
)

type status struct {
	LastActivity time.Time `json:"lastActivity"`
	Busy         bool      `json:"busy"`
}

func (h *harness) status() status {
	h.t.Helper()
	res := h.do(http.MethodGet, "/v1/status", nil)
	if res.status != http.StatusOK {
		h.t.Fatalf("status %d: %s", res.status, res.body)
	}
	var s status
	res.json(h.t, &s)
	return s
}

func TestReadyz(t *testing.T) {
	h := newHarness(t)

	if res := h.do(http.MethodGet, "/v1/readyz", nil); res.status != http.StatusOK {
		t.Fatalf("status %d", res.status)
	}
}

func TestStatusIsBusyWhileACommandRuns(t *testing.T) {
	h := newHarness(t)
	if h.status().Busy {
		t.Fatal("busy before any command")
	}

	done := make(chan struct{})
	go func() {
		defer close(done)
		h.exec("sleep 1", 5)
	}()
	deadline := time.Now().Add(900 * time.Millisecond)
	for !h.status().Busy {
		if time.Now().After(deadline) {
			t.Fatal("never reported busy while the command ran")
		}
		time.Sleep(20 * time.Millisecond)
	}
	<-done

	if h.status().Busy {
		t.Fatal("still busy after the command finished")
	}
}

func TestOnlyWorkRequestsUpdateLastActivity(t *testing.T) {
	h := newHarness(t)
	initial := h.status().LastActivity

	time.Sleep(20 * time.Millisecond)
	h.do(http.MethodGet, "/v1/readyz", nil)
	h.status()
	if got := h.status().LastActivity; !got.Equal(initial) {
		t.Fatalf("readyz or status changed lastActivity from %s to %s", initial, got)
	}

	for name, call := range map[string]func(){
		"exec": func() { h.exec("true", 5) },
		"put":  func() { h.put("a.txt", []byte("x")) },
		"get":  func() { h.get("a.txt") },
		"stat": func() { h.stat("a.txt") },
	} {
		before := h.status().LastActivity
		time.Sleep(20 * time.Millisecond)
		call()
		if after := h.status().LastActivity; !after.After(before) {
			t.Errorf("%s did not update lastActivity", name)
		}
	}
}

func TestUnknownEndpointsAndMethods(t *testing.T) {
	h := newHarness(t)

	if res := h.do(http.MethodGet, "/v1/unknown", nil); res.status != http.StatusNotFound {
		t.Errorf("unknown endpoint: status %d", res.status)
	}
	if res := h.do(http.MethodGet, "/v1/exec", nil); res.status != http.StatusMethodNotAllowed {
		t.Errorf("GET exec: status %d", res.status)
	}
	if res := h.do(http.MethodDelete, "/v1/files?path=a", nil); res.status != http.StatusMethodNotAllowed {
		t.Errorf("DELETE files: status %d", res.status)
	}
}
