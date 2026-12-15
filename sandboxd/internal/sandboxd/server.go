// Package sandboxd serves the HTTP API that runs commands and moves files inside a sandbox actor.
//
// It never logs commands, command output, paths or file content.
package sandboxd

import (
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// Error codes in sandboxd responses. The file and path codes match the sandbox protocol.
const (
	CodeInvalidRequest   = "INVALID_REQUEST"
	CodeInvalidPath      = "INVALID_PATH"
	CodeFileNotFound     = "FILE_NOT_FOUND"
	CodeNotAFile         = "NOT_A_FILE"
	CodeDocumentTooLarge = "DOCUMENT_TOO_LARGE"
	CodeNotFound         = "NOT_FOUND"
	CodeMethodNotAllowed = "METHOD_NOT_ALLOWED"
	CodeInternal         = "INTERNAL"
)

// Protocol limits. They are constants of the sandbox protocol, not configuration.
const (
	MaxFileBytes       = 8 << 20
	MaxOutputChars     = 30_000
	MinTimeoutSeconds  = 1
	MaxTimeoutSeconds  = 240
	killGracePeriod    = 2 * time.Second
	maxExecRequestSize = 1 << 20
)

// Server is the sandboxd HTTP handler.
type Server struct {
	root  *os.Root
	shell string
	dir   string

	execMu sync.Mutex
	busy   atomic.Int64

	activityMu   sync.Mutex
	lastActivity time.Time

	now func() time.Time
	mux *http.ServeMux
}

// New returns a Server for the workspace directory. The directory must exist.
func New(workspace string) (*Server, error) {
	root, err := os.OpenRoot(workspace)
	if err != nil {
		return nil, fmt.Errorf("open workspace: %w", err)
	}
	s := &Server{
		root:  root,
		shell: "/bin/sh",
		dir:   root.Name(),
		now:   time.Now,
	}
	s.lastActivity = s.now().UTC()
	s.mux = http.NewServeMux()
	s.mux.HandleFunc("/v1/readyz", s.handleReadyz)
	s.mux.HandleFunc("/v1/status", s.handleStatus)
	s.mux.HandleFunc("/v1/exec", s.tracked(s.handleExec))
	s.mux.HandleFunc("/v1/files", s.tracked(s.handleFiles))
	s.mux.HandleFunc("/v1/stat", s.tracked(s.handleStat))
	s.mux.HandleFunc("/", func(w http.ResponseWriter, _ *http.Request) {
		writeError(w, http.StatusNotFound, CodeNotFound, "no such endpoint")
	})
	return s, nil
}

// Close releases the workspace.
func (s *Server) Close() error {
	return s.root.Close()
}

func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	s.mux.ServeHTTP(w, r)
}

// tracked records activity when a request starts and when it ends.
func (s *Server) tracked(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		s.touch()
		defer s.touch()
		next(w, r)
	}
}

func (s *Server) touch() {
	s.activityMu.Lock()
	s.lastActivity = s.now().UTC()
	s.activityMu.Unlock()
}

func (s *Server) handleReadyz(w http.ResponseWriter, r *http.Request) {
	if !allowMethod(w, r, http.MethodGet) {
		return
	}
	w.WriteHeader(http.StatusOK)
}

type statusResponse struct {
	LastActivity time.Time `json:"lastActivity"`
	Busy         bool      `json:"busy"`
}

func (s *Server) handleStatus(w http.ResponseWriter, r *http.Request) {
	if !allowMethod(w, r, http.MethodGet) {
		return
	}
	s.activityMu.Lock()
	last := s.lastActivity
	s.activityMu.Unlock()
	writeJSON(w, http.StatusOK, statusResponse{LastActivity: last, Busy: s.busy.Load() > 0})
}

type errorResponse struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}

func writeError(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, errorResponse{Code: code, Message: message})
}

func writeJSON(w http.ResponseWriter, status int, body any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(body)
}

func allowMethod(w http.ResponseWriter, r *http.Request, methods ...string) bool {
	for _, m := range methods {
		if r.Method == m {
			return true
		}
	}
	w.Header().Set("Allow", strings.Join(methods, ", "))
	writeError(w, http.StatusMethodNotAllowed, CodeMethodNotAllowed, "method not allowed")
	return false
}
