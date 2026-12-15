// Command sandboxd serves exec and file operations for one sandbox actor.
package main

import (
	"context"
	"errors"
	"flag"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/Sijoma/c8-agentic-sandbox-k8s/sandboxd/internal/sandboxd"
)

func main() {
	listen := flag.String("listen", ":80", "address to serve on")
	workspace := flag.String("workspace", "/workspace", "directory every command runs in and every path is relative to")
	flag.Parse()

	if err := os.MkdirAll(*workspace, 0o755); err != nil {
		log.Fatalf("sandboxd: create workspace: %v", err)
	}
	server, err := sandboxd.New(*workspace)
	if err != nil {
		log.Fatalf("sandboxd: %v", err)
	}
	defer server.Close()

	httpServer := &http.Server{
		Addr:              *listen,
		Handler:           server,
		ReadHeaderTimeout: 10 * time.Second,
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer stop()
	go func() {
		<-ctx.Done()
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = httpServer.Shutdown(shutdownCtx)
	}()

	// Only lifecycle events are logged: never commands, output, paths or file content.
	log.Printf("sandboxd: serving on %s", *listen)
	if err := httpServer.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatalf("sandboxd: %v", err)
	}
}
