package sandboxd_test

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"

	"github.com/Sijoma/c8-agentic-sandbox-k8s/sandboxd/internal/sandboxd"
)

type harness struct {
	t         *testing.T
	workspace string
	server    *httptest.Server
}

func newHarness(t *testing.T) *harness {
	t.Helper()
	workspace := t.TempDir()
	s, err := sandboxd.New(workspace)
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	ts := httptest.NewServer(s)
	t.Cleanup(func() {
		ts.Close()
		_ = s.Close()
	})
	return &harness{t: t, workspace: workspace, server: ts}
}

type response struct {
	status int
	body   []byte
}

func (r response) json(t *testing.T, v any) {
	t.Helper()
	if err := json.Unmarshal(r.body, v); err != nil {
		t.Fatalf("decode %q: %v", r.body, err)
	}
}

type apiError struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}

func (r response) errorCode(t *testing.T) string {
	t.Helper()
	var e apiError
	r.json(t, &e)
	return e.Code
}

func (h *harness) do(method, path string, body io.Reader) response {
	h.t.Helper()
	req, err := http.NewRequest(method, h.server.URL+path, body)
	if err != nil {
		h.t.Fatalf("request: %v", err)
	}
	res, err := h.server.Client().Do(req)
	if err != nil {
		h.t.Fatalf("%s %s: %v", method, path, err)
	}
	defer res.Body.Close()
	data, err := io.ReadAll(res.Body)
	if err != nil {
		h.t.Fatalf("read body: %v", err)
	}
	return response{status: res.StatusCode, body: data}
}

func fileURL(endpoint, path string) string {
	return endpoint + "?path=" + url.QueryEscape(path)
}

func (h *harness) put(path string, data []byte) response {
	h.t.Helper()
	return h.do(http.MethodPut, fileURL("/v1/files", path), bytes.NewReader(data))
}

func (h *harness) get(path string) response {
	h.t.Helper()
	return h.do(http.MethodGet, fileURL("/v1/files", path), nil)
}

func (h *harness) stat(path string) response {
	h.t.Helper()
	return h.do(http.MethodGet, fileURL("/v1/stat", path), nil)
}

type execResult struct {
	ExitCode  *int   `json:"exitCode"`
	Output    string `json:"output"`
	TimedOut  bool   `json:"timedOut"`
	Truncated bool   `json:"truncated"`
}

func (h *harness) execRaw(body string) response {
	h.t.Helper()
	return h.do(http.MethodPost, "/v1/exec", bytes.NewBufferString(body))
}

func (h *harness) exec(command string, timeoutSeconds int) execResult {
	h.t.Helper()
	body, _ := json.Marshal(map[string]any{"command": command, "timeoutSeconds": timeoutSeconds})
	res := h.execRaw(string(body))
	if res.status != http.StatusOK {
		h.t.Fatalf("exec status %d: %s", res.status, res.body)
	}
	var out execResult
	res.json(h.t, &out)
	return out
}
