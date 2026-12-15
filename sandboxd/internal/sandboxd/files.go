package sandboxd

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"io"
	"io/fs"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
)

// validatePath applies the protocol's lexical path rules: not empty, relative, no ".." segment.
func validatePath(p string) bool {
	if p == "" || strings.HasPrefix(p, "/") || strings.ContainsRune(p, 0) {
		return false
	}
	for _, segment := range strings.Split(p, "/") {
		if segment == ".." {
			return false
		}
	}
	return true
}

// pathParam returns the path query parameter, or writes INVALID_PATH and returns false. Besides the lexical rules it
// resolves symlinks component by component and rejects a path that leaves the workspace. os.Root confines the file
// operations as a second layer, but does not catch a symlinked intermediate directory under gVisor (observed with
// Substrate v1.0.1), so this walk is the check that decides.
func (s *Server) pathParam(w http.ResponseWriter, r *http.Request) (string, bool) {
	values, ok := r.URL.Query()["path"]
	if !ok || len(values) != 1 || !validatePath(values[0]) {
		writeError(w, http.StatusBadRequest, CodeInvalidPath, "path must be a non-empty relative path without '..'")
		return "", false
	}
	if s.escapes(values[0]) {
		writeError(w, http.StatusBadRequest, CodeInvalidPath, "path resolves outside the workspace")
		return "", false
	}
	return values[0], true
}

// fileError maps a file-system error to a response. os.Root rejects symlinks that leave the workspace;
// escapes classifies those rejections as INVALID_PATH.
func (s *Server) fileError(w http.ResponseWriter, name string, err error) {
	switch {
	case s.escapes(name):
		writeError(w, http.StatusBadRequest, CodeInvalidPath, "path resolves outside the workspace")
	case errors.Is(err, fs.ErrNotExist):
		writeError(w, http.StatusNotFound, CodeFileNotFound, "file not found")
	case errors.Is(err, syscall.EISDIR), errors.Is(err, syscall.ENOTDIR):
		writeError(w, http.StatusConflict, CodeNotAFile, "path is not a file")
	default:
		writeError(w, http.StatusInternalServerError, CodeInternal, "file operation failed")
	}
}

// escapes reports whether name, after resolving symlinks in its existing prefix, lies outside the workspace.
func (s *Server) escapes(name string) bool {
	base, err := filepath.EvalSymlinks(s.dir)
	if err != nil {
		return false
	}
	current := base
	for _, segment := range strings.Split(name, "/") {
		if segment == "" || segment == "." {
			continue
		}
		next := filepath.Join(current, segment)
		resolved, err := filepath.EvalSymlinks(next)
		if err != nil {
			// A dangling symlink still escapes if its target does.
			target, linkErr := os.Readlink(next)
			if linkErr != nil {
				return false
			}
			if !filepath.IsAbs(target) {
				target = filepath.Join(current, target)
			}
			return !within(base, filepath.Clean(target))
		}
		if !within(base, resolved) {
			return true
		}
		current = resolved
	}
	return false
}

func within(base, p string) bool {
	rel, err := filepath.Rel(base, p)
	return err == nil && rel != ".." && !strings.HasPrefix(rel, "../")
}

func (s *Server) handleFiles(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodPut:
		s.putFile(w, r)
	case http.MethodGet:
		s.getFile(w, r)
	default:
		allowMethod(w, r, http.MethodGet, http.MethodPut)
	}
}

func (s *Server) putFile(w http.ResponseWriter, r *http.Request) {
	name, ok := s.pathParam(w, r)
	if !ok {
		return
	}
	if r.ContentLength > MaxFileBytes {
		writeError(w, http.StatusRequestEntityTooLarge, CodeDocumentTooLarge, "file is larger than 8 MiB")
		return
	}
	data, err := io.ReadAll(io.LimitReader(r.Body, MaxFileBytes+1))
	if err != nil {
		writeError(w, http.StatusBadRequest, CodeInvalidRequest, "request body could not be read")
		return
	}
	if len(data) > MaxFileBytes {
		writeError(w, http.StatusRequestEntityTooLarge, CodeDocumentTooLarge, "file is larger than 8 MiB")
		return
	}

	if info, err := s.root.Stat(name); err == nil && info.IsDir() {
		writeError(w, http.StatusConflict, CodeNotAFile, "path is a directory")
		return
	}
	if dir := filepath.Dir(name); dir != "." {
		if err := s.root.MkdirAll(dir, 0o755); err != nil {
			s.fileError(w, name, err)
			return
		}
	}
	// Write a temporary file beside the target, then rename it, so a reader never sees a partial file.
	tmp := filepath.Join(filepath.Dir(name), ".sandboxd-upload-"+randomSuffix())
	f, err := s.root.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o644)
	if err != nil {
		s.fileError(w, name, err)
		return
	}
	_, writeErr := f.Write(data)
	closeErr := f.Close()
	if writeErr != nil || closeErr != nil {
		_ = s.root.Remove(tmp)
		writeError(w, http.StatusInternalServerError, CodeInternal, "file could not be written")
		return
	}
	if err := s.root.Rename(tmp, name); err != nil {
		_ = s.root.Remove(tmp)
		s.fileError(w, name, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) getFile(w http.ResponseWriter, r *http.Request) {
	name, ok := s.pathParam(w, r)
	if !ok {
		return
	}
	// O_NONBLOCK keeps a named pipe from blocking the open; the type check below rejects it.
	f, err := s.root.OpenFile(name, os.O_RDONLY|syscall.O_NONBLOCK, 0)
	if err != nil {
		s.fileError(w, name, err)
		return
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		s.fileError(w, name, err)
		return
	}
	if !info.Mode().IsRegular() {
		writeError(w, http.StatusConflict, CodeNotAFile, "path is not a file")
		return
	}
	if info.Size() > MaxFileBytes {
		writeError(w, http.StatusRequestEntityTooLarge, CodeDocumentTooLarge, "file is larger than 8 MiB")
		return
	}
	// The file can grow after the size check; read it whole before sending anything.
	data, err := io.ReadAll(io.LimitReader(f, MaxFileBytes+1))
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternal, "file could not be read")
		return
	}
	if len(data) > MaxFileBytes {
		writeError(w, http.StatusRequestEntityTooLarge, CodeDocumentTooLarge, "file is larger than 8 MiB")
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Length", strconv.Itoa(len(data)))
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(data)
}

type statResponse struct {
	Type string `json:"type"`
	Size int64  `json:"size"`
}

func (s *Server) handleStat(w http.ResponseWriter, r *http.Request) {
	if !allowMethod(w, r, http.MethodGet) {
		return
	}
	name, ok := s.pathParam(w, r)
	if !ok {
		return
	}
	info, err := s.root.Stat(name)
	if err != nil {
		s.fileError(w, name, err)
		return
	}
	kind := "other"
	switch {
	case info.Mode().IsRegular():
		kind = "file"
	case info.IsDir():
		kind = "dir"
	}
	writeJSON(w, http.StatusOK, statResponse{Type: kind, Size: info.Size()})
}

func randomSuffix() string {
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}
