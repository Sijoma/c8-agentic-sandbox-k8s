package sandboxd_test

import (
	"bytes"
	"net/http"
	"os"
	"path/filepath"
	"syscall"
	"testing"
)

func TestFileRoundTripCreatesParentDirectories(t *testing.T) {
	h := newHarness(t)
	content := []byte("print('hi')\n")

	if res := h.put("src/app/main.py", content); res.status != http.StatusNoContent {
		t.Fatalf("put status %d: %s", res.status, res.body)
	}
	res := h.get("src/app/main.py")

	if res.status != http.StatusOK || !bytes.Equal(res.body, content) {
		t.Fatalf("get status %d body %q", res.status, res.body)
	}
	if got := h.exec("cat src/app/main.py", 5); got.Output != string(content) {
		t.Fatalf("command sees %q", got.Output)
	}
}

func TestPutReplacesAnExistingFile(t *testing.T) {
	h := newHarness(t)

	h.put("a.txt", []byte("old content"))
	h.put("a.txt", []byte("new"))

	if res := h.get("a.txt"); string(res.body) != "new" {
		t.Fatalf("body = %q, want %q", res.body, "new")
	}
}

func TestFilesAcceptExactly8MiBAndRejectMore(t *testing.T) {
	h := newHarness(t)
	limit := 8 << 20

	if res := h.put("max.bin", make([]byte, limit)); res.status != http.StatusNoContent {
		t.Fatalf("put of 8 MiB: status %d", res.status)
	}
	if res := h.get("max.bin"); res.status != http.StatusOK || len(res.body) != limit {
		t.Fatalf("get of 8 MiB: status %d length %d", res.status, len(res.body))
	}

	res := h.put("big.bin", make([]byte, limit+1))
	if res.status != http.StatusRequestEntityTooLarge || res.errorCode(t) != "DOCUMENT_TOO_LARGE" {
		t.Fatalf("put of 8 MiB + 1: status %d body %s", res.status, res.body)
	}
	if _, err := os.Stat(filepath.Join(h.workspace, "big.bin")); !os.IsNotExist(err) {
		t.Fatal("rejected upload left a file")
	}

	h.exec("head -c 8388609 /dev/zero > big.bin", 10)
	res = h.get("big.bin")
	if res.status != http.StatusRequestEntityTooLarge || res.errorCode(t) != "DOCUMENT_TOO_LARGE" {
		t.Fatalf("get of 8 MiB + 1: status %d body %s", res.status, res.body)
	}
}

func TestGetReportsMissingFilesAndDirectories(t *testing.T) {
	h := newHarness(t)
	h.exec("mkdir -p reports", 5)

	if res := h.get("missing.txt"); res.status != http.StatusNotFound || res.errorCode(t) != "FILE_NOT_FOUND" {
		t.Fatalf("missing: status %d body %s", res.status, res.body)
	}
	if res := h.get("reports"); res.status != http.StatusConflict || res.errorCode(t) != "NOT_A_FILE" {
		t.Fatalf("directory: status %d body %s", res.status, res.body)
	}
	if res := h.put("reports", []byte("x")); res.status != http.StatusConflict || res.errorCode(t) != "NOT_A_FILE" {
		t.Fatalf("put over directory: status %d body %s", res.status, res.body)
	}
}

func TestGetRejectsANamedPipeWithoutBlocking(t *testing.T) {
	h := newHarness(t)
	if err := syscall.Mkfifo(filepath.Join(h.workspace, "pipe"), 0o644); err != nil {
		t.Skipf("mkfifo: %v", err)
	}

	if res := h.get("pipe"); res.status != http.StatusConflict || res.errorCode(t) != "NOT_A_FILE" {
		t.Fatalf("status %d body %s", res.status, res.body)
	}
}

func TestStatDescribesFilesAndDirectories(t *testing.T) {
	h := newHarness(t)
	h.put("out/report.txt", []byte("12345"))

	var file, dir struct {
		Type string `json:"type"`
		Size int64  `json:"size"`
	}
	h.stat("out/report.txt").json(t, &file)
	h.stat("out").json(t, &dir)

	if file.Type != "file" || file.Size != 5 {
		t.Fatalf("file stat = %+v", file)
	}
	if dir.Type != "dir" {
		t.Fatalf("dir stat = %+v", dir)
	}
	if res := h.stat("nothing"); res.status != http.StatusNotFound || res.errorCode(t) != "FILE_NOT_FOUND" {
		t.Fatalf("missing: status %d body %s", res.status, res.body)
	}
}

func TestPathRulesApplyToEveryFileEndpoint(t *testing.T) {
	invalid := []string{"", "/etc/passwd", "..", "../outside", "a/../b", "a/..", "nul\x00byte"}
	h := newHarness(t)
	for _, p := range invalid {
		for name, call := range map[string]func(string) response{
			"put":  func(p string) response { return h.put(p, []byte("x")) },
			"get":  h.get,
			"stat": h.stat,
		} {
			res := call(p)
			if res.status != http.StatusBadRequest || res.errorCode(t) != "INVALID_PATH" {
				t.Errorf("%s %q: status %d body %s, want 400 INVALID_PATH", name, p, res.status, res.body)
			}
		}
	}
	if res := h.do(http.MethodGet, "/v1/files", nil); res.status != http.StatusBadRequest || res.errorCode(t) != "INVALID_PATH" {
		t.Errorf("missing path parameter: status %d body %s", res.status, res.body)
	}
}

func TestSymlinksThatLeaveTheWorkspaceAreRejected(t *testing.T) {
	h := newHarness(t)
	outside := t.TempDir()
	secret := filepath.Join(outside, "secret.txt")
	if err := os.WriteFile(secret, []byte("do not read"), 0o600); err != nil {
		t.Fatal(err)
	}
	mustSymlink(t, secret, filepath.Join(h.workspace, "file-link"))
	mustSymlink(t, outside, filepath.Join(h.workspace, "dir-link"))
	mustSymlink(t, filepath.Join(outside, "new.txt"), filepath.Join(h.workspace, "dangling-link"))

	checks := map[string]response{
		"get through file link":  h.get("file-link"),
		"get through dir link":   h.get("dir-link/secret.txt"),
		"stat through dir link":  h.stat("dir-link/secret.txt"),
		"put through dir link":   h.put("dir-link/written.txt", []byte("x")),
		"put through dangling":   h.put("dangling-link", []byte("x")),
		"put below dir link":     h.put("dir-link/sub/written.txt", []byte("x")),
		"stat of dir link":       h.stat("dir-link"),
		"stat through file link": h.stat("file-link"),
	}
	for name, res := range checks {
		if res.status != http.StatusBadRequest || res.errorCode(t) != "INVALID_PATH" {
			t.Errorf("%s: status %d body %s, want 400 INVALID_PATH", name, res.status, res.body)
		}
	}
	for _, name := range []string{"written.txt", "new.txt", "sub"} {
		if _, err := os.Lstat(filepath.Join(outside, name)); !os.IsNotExist(err) {
			t.Errorf("%s was created outside the workspace", name)
		}
	}
}

func TestSymlinksInsideTheWorkspaceWork(t *testing.T) {
	h := newHarness(t)
	h.put("data/real.txt", []byte("inside"))
	mustSymlink(t, "data/real.txt", filepath.Join(h.workspace, "link.txt"))

	if res := h.get("link.txt"); res.status != http.StatusOK || string(res.body) != "inside" {
		t.Fatalf("status %d body %q", res.status, res.body)
	}
}

func mustSymlink(t *testing.T, target, link string) {
	t.Helper()
	if err := os.Symlink(target, link); err != nil {
		t.Fatal(err)
	}
}
