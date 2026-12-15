package sandboxd_test

import (
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestExecRunsInWorkspaceWithMergedOutput(t *testing.T) {
	h := newHarness(t)
	if err := os.WriteFile(filepath.Join(h.workspace, "input.txt"), []byte("hello"), 0o644); err != nil {
		t.Fatal(err)
	}

	got := h.exec("cat input.txt; echo; echo to-stderr >&2; echo after", 10)

	if got.ExitCode == nil || *got.ExitCode != 0 {
		t.Fatalf("exitCode = %v, want 0", got.ExitCode)
	}
	if want := "hello\nto-stderr\nafter\n"; got.Output != want {
		t.Fatalf("output = %q, want %q", got.Output, want)
	}
	if got.TimedOut || got.Truncated {
		t.Fatalf("timedOut=%v truncated=%v, want both false", got.TimedOut, got.Truncated)
	}
}

func TestExecReportsNonZeroExitCode(t *testing.T) {
	h := newHarness(t)

	got := h.exec("echo failing; exit 3", 10)

	if got.ExitCode == nil || *got.ExitCode != 3 {
		t.Fatalf("exitCode = %v, want 3", got.ExitCode)
	}
	if got.Output != "failing\n" {
		t.Fatalf("output = %q", got.Output)
	}
}

func TestExecFilesPersistBetweenCalls(t *testing.T) {
	h := newHarness(t)

	h.exec("echo 42 > answer.txt", 10)
	got := h.exec("cat answer.txt", 10)

	if got.Output != "42\n" {
		t.Fatalf("output = %q, want %q", got.Output, "42\n")
	}
}

func TestExecTimeoutKillsTheProcessGroup(t *testing.T) {
	h := newHarness(t)

	// The child ignores SIGTERM, so only the SIGKILL after the grace period stops it.
	start := time.Now()
	got := h.exec(`sh -c 'trap "" TERM; while true; do date +%s > alive; sleep 0.1; done' & echo started; wait`, 1)
	elapsed := time.Since(start)

	if !got.TimedOut || got.ExitCode != nil || got.Output != "" || got.Truncated {
		t.Fatalf("got %+v, want timedOut with null exitCode and empty output", got)
	}
	if elapsed < time.Second || elapsed > 6*time.Second {
		t.Fatalf("exec took %s, want about 1 s timeout plus 2 s grace", elapsed)
	}
	before, err := os.ReadFile(filepath.Join(h.workspace, "alive"))
	if err != nil {
		t.Fatal(err)
	}
	time.Sleep(1500 * time.Millisecond)
	after, err := os.ReadFile(filepath.Join(h.workspace, "alive"))
	if err != nil {
		t.Fatal(err)
	}
	if string(before) != string(after) {
		t.Fatal("background child kept running after the timeout")
	}
}

func TestExecKeepsTheLast30000Characters(t *testing.T) {
	h := newHarness(t)

	// 30,005 characters: "start" followed by 30,000 x's.
	got := h.exec(`printf start; i=0; while [ $i -lt 300 ]; do printf '%0100d' 0 | tr 0 x; i=$((i+1)); done`, 30)

	if !got.Truncated {
		t.Fatal("truncated = false, want true")
	}
	if got.Output != strings.Repeat("x", 30000) {
		t.Fatalf("output has %d characters starting %q, want 30000 x's", len([]rune(got.Output)), got.Output[:10])
	}
}

func TestExecCountsCharactersNotBytes(t *testing.T) {
	h := newHarness(t)

	// 30,000 two-byte characters fit; one more ASCII character pushes the first one out.
	got := h.exec(`i=0; while [ $i -lt 300 ]; do j=0; while [ $j -lt 100 ]; do printf 'é'; j=$((j+1)); done; i=$((i+1)); done; printf Z`, 60)

	runes := []rune(got.Output)
	if !got.Truncated || len(runes) != 30000 || runes[len(runes)-1] != 'Z' || runes[0] != 'é' {
		t.Fatalf("truncated=%v characters=%d last=%q", got.Truncated, len(runes), runes[len(runes)-1])
	}
}

func TestExecOutputOfExactly30000CharactersIsNotTruncated(t *testing.T) {
	h := newHarness(t)

	got := h.exec(`i=0; while [ $i -lt 300 ]; do printf '%0100d' 0; i=$((i+1)); done`, 30)

	if got.Truncated || len(got.Output) != 30000 {
		t.Fatalf("truncated=%v length=%d, want false and 30000", got.Truncated, len(got.Output))
	}
}

func TestExecRunsOneCommandAtATime(t *testing.T) {
	h := newHarness(t)

	// Each command takes a directory lock; an overlapping command would fail to create it.
	var wg sync.WaitGroup
	results := make([]execResult, 3)
	for i := range results {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			results[i] = h.exec("mkdir lock && sleep 0.3 && rmdir lock", 10)
		}(i)
	}
	wg.Wait()

	for i, got := range results {
		if got.ExitCode == nil || *got.ExitCode != 0 {
			t.Fatalf("command %d: exitCode=%v output=%q; commands overlapped", i, got.ExitCode, got.Output)
		}
	}
}

func TestExecRejectsInvalidRequests(t *testing.T) {
	cases := map[string]string{
		"blank command":      `{"command": "  ", "timeoutSeconds": 10}`,
		"missing timeout":    `{"command": "true"}`,
		"zero timeout":       `{"command": "true", "timeoutSeconds": 0}`,
		"timeout above 240":  `{"command": "true", "timeoutSeconds": 241}`,
		"not json":           `command=true`,
		"unknown field":      `{"command": "true", "timeoutSeconds": 10, "env": {}}`,
		"fractional timeout": `{"command": "true", "timeoutSeconds": 1.5}`,
	}
	for name, body := range cases {
		t.Run(name, func(t *testing.T) {
			h := newHarness(t)
			res := h.execRaw(body)
			if res.status != http.StatusBadRequest || res.errorCode(t) != "INVALID_REQUEST" {
				t.Fatalf("status %d body %s, want 400 INVALID_REQUEST", res.status, res.body)
			}
		})
	}
}

func TestExecAcceptsTheMaximumTimeout(t *testing.T) {
	h := newHarness(t)

	got := h.exec("true", 240)

	if got.ExitCode == nil || *got.ExitCode != 0 {
		t.Fatalf("exitCode = %v, want 0", got.ExitCode)
	}
}

func TestExecDoesNotHangOnABackgroundProcessThatHoldsOutput(t *testing.T) {
	h := newHarness(t)

	start := time.Now()
	got := h.exec("sleep 30 & echo $! > bg.pid; echo done", 10)

	if elapsed := time.Since(start); elapsed > 5*time.Second {
		t.Fatalf("exec took %s, want it to return after the shell exits", elapsed)
	}
	if got.ExitCode == nil || *got.ExitCode != 0 || got.Output != "done\n" {
		t.Fatalf("got %+v", got)
	}
	h.exec("kill $(cat bg.pid)", 5)
}

func TestExecReportsASignalledShellAs128PlusSignal(t *testing.T) {
	h := newHarness(t)

	got := h.exec("kill -9 $$", 10)

	if got.ExitCode == nil || *got.ExitCode != 137 {
		t.Fatalf("exitCode = %v, want 137", got.ExitCode)
	}
}
