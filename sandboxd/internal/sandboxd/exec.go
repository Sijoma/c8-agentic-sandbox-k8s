package sandboxd

import (
	"encoding/json"
	"errors"
	"net/http"
	"os/exec"
	"strings"
	"sync"
	"syscall"
	"time"
	"unicode/utf8"
)

type execRequest struct {
	Command        string `json:"command"`
	TimeoutSeconds *int   `json:"timeoutSeconds"`
}

type execResponse struct {
	ExitCode  *int   `json:"exitCode"`
	Output    string `json:"output"`
	TimedOut  bool   `json:"timedOut"`
	Truncated bool   `json:"truncated"`
}

func (s *Server) handleExec(w http.ResponseWriter, r *http.Request) {
	if !allowMethod(w, r, http.MethodPost) {
		return
	}
	var req execRequest
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxExecRequestSize))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeInvalidRequest, "request body is not a valid exec request")
		return
	}
	if strings.TrimSpace(req.Command) == "" {
		writeError(w, http.StatusBadRequest, CodeInvalidRequest, "command is required")
		return
	}
	if req.TimeoutSeconds == nil || *req.TimeoutSeconds < MinTimeoutSeconds || *req.TimeoutSeconds > MaxTimeoutSeconds {
		writeError(w, http.StatusBadRequest, CodeInvalidRequest, "timeoutSeconds must be between 1 and 240")
		return
	}

	s.busy.Add(1)
	defer s.busy.Add(-1)
	s.execMu.Lock()
	defer s.execMu.Unlock()

	result, err := s.run(req.Command, time.Duration(*req.TimeoutSeconds)*time.Second)
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternal, "command could not be started")
		return
	}
	writeJSON(w, http.StatusOK, result)
}

// run executes command with /bin/sh in the workspace, in its own process group.
func (s *Server) run(command string, timeout time.Duration) (execResponse, error) {
	output := &tailBuffer{limit: MaxOutputChars * utf8.UTFMax}
	cmd := exec.Command(s.shell, "-c", command)
	cmd.Dir = s.dir
	cmd.Stdout = output
	cmd.Stderr = output
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	// A background process can keep the output pipe open after the shell exits.
	// Stop waiting for that pipe instead of hanging the request.
	cmd.WaitDelay = time.Second

	if err := cmd.Start(); err != nil {
		return execResponse{}, err
	}
	pgid := cmd.Process.Pid

	done := make(chan struct{})
	var timedOut bool
	var timeoutMu sync.Mutex
	timer := time.AfterFunc(timeout, func() {
		timeoutMu.Lock()
		timedOut = true
		timeoutMu.Unlock()
		_ = syscall.Kill(-pgid, syscall.SIGTERM)
		select {
		case <-done:
		case <-time.After(killGracePeriod):
			_ = syscall.Kill(-pgid, syscall.SIGKILL)
		}
	})

	waitErr := cmd.Wait()
	close(done)
	timer.Stop()

	timeoutMu.Lock()
	expired := timedOut
	timeoutMu.Unlock()
	if expired {
		// The SIGTERM may have let the shell exit while children ignore it.
		_ = syscall.Kill(-pgid, syscall.SIGKILL)
		return execResponse{ExitCode: nil, Output: "", TimedOut: true, Truncated: false}, nil
	}

	var exitErr *exec.ExitError
	if waitErr != nil && !errors.As(waitErr, &exitErr) && !errors.Is(waitErr, exec.ErrWaitDelay) {
		return execResponse{}, waitErr
	}
	code := exitCode(cmd)
	text, truncated := output.tail(MaxOutputChars)
	return execResponse{ExitCode: &code, Output: text, Truncated: truncated}, nil
}

// exitCode returns the shell's exit status, or 128 plus the signal for a signalled shell.
func exitCode(cmd *exec.Cmd) int {
	state := cmd.ProcessState
	if status, ok := state.Sys().(syscall.WaitStatus); ok && status.Signaled() {
		return 128 + int(status.Signal())
	}
	return state.ExitCode()
}

// tailBuffer keeps the last limit bytes written to it.
type tailBuffer struct {
	mu      sync.Mutex
	limit   int
	buf     []byte
	written int64
}

func (b *tailBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.written += int64(len(p))
	if len(p) >= b.limit {
		b.buf = append(b.buf[:0], p[len(p)-b.limit:]...)
		return len(p), nil
	}
	if over := len(b.buf) + len(p) - b.limit; over > 0 {
		b.buf = append(b.buf[:0], b.buf[over:]...)
	}
	b.buf = append(b.buf, p...)
	return len(p), nil
}

// tail returns the last maxChars characters and whether anything was cut.
func (b *tailBuffer) tail(maxChars int) (string, bool) {
	b.mu.Lock()
	defer b.mu.Unlock()
	data := b.buf
	dropped := b.written > int64(len(b.buf))
	if dropped {
		// The cut may have split a character; skip its continuation bytes.
		for len(data) > 0 && !utf8.RuneStart(data[0]) {
			data = data[1:]
		}
	}
	text := strings.ToValidUTF8(string(data), "\uFFFD")
	truncated := dropped
	if utf8.RuneCountInString(text) > maxChars {
		runes := []rune(text)
		text = string(runes[len(runes)-maxChars:])
		truncated = true
	}
	return text, truncated
}
