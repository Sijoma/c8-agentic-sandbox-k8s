// Command controller suspends idle sandbox actors, tombstones actors past their lifetime, and deletes tombstones
// after their retention (SPEC.md section 8).
//
// It logs actor names and counts only: never commands, output or file content.
package main

import (
	"context"
	"errors"
	"flag"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promhttp"
	ateapi "go.ate.dev/substrate/api/ateapi/v1"

	"github.com/Sijoma/c8-agentic-sandbox-k8s/controller/internal/reconcile"
	"github.com/Sijoma/c8-agentic-sandbox-k8s/controller/internal/router"
	"github.com/Sijoma/c8-agentic-sandbox-k8s/controller/internal/substrate"
	"github.com/Sijoma/c8-agentic-sandbox-k8s/controller/internal/tlsfiles"
)

var (
	actorsGauge = prometheus.NewGaugeVec(prometheus.GaugeOpts{
		Name: "sandbox_controller_actors", Help: "Actors seen in the last pass, by state.",
	}, []string{"atespace", "state"})
	actionsTotal = prometheus.NewCounterVec(prometheus.CounterOpts{
		Name: "sandbox_controller_actions_total", Help: "Suspends, tombstones and deletes done.",
	}, []string{"atespace", "action"})
	errorsTotal = prometheus.NewCounterVec(prometheus.CounterOpts{
		Name: "sandbox_controller_errors_total", Help: "Failed operations, by operation.",
	}, []string{"atespace", "operation"})
	passSeconds = prometheus.NewHistogramVec(prometheus.HistogramOpts{
		Name: "sandbox_controller_pass_seconds", Help: "Duration of one pass over an atespace.",
	}, []string{"atespace"})
)

func main() {
	var (
		apiTarget     = flag.String("api-target", "dns:///api.ate-system.svc:443", "gRPC target of ate-api-server")
		apiServerName = flag.String("api-server-name", "api.ate-system.svc", "name in the ate-api serving certificate")
		tokenFile     = flag.String("api-token-file", "/run/substrate/api/token", "projected ServiceAccount token for ate-api")
		routerURL     = flag.String("router-url", "https://atenet-router.ate-system.svc", "atenet-router HTTPS endpoint")
		routerName    = flag.String("router-server-name", "atenet-router.ate-system.svc", "name in the router serving certificate")
		trustBundle   = flag.String("service-trust-bundle", "/run/substrate/router/service-ca.pem", "servicedns trust bundle")
		credentials   = flag.String("router-client-credentials", "/run/substrate/router/credential-bundle.pem", "router client key and chain")
		atespaces     = flag.String("atespaces", "c8-poc", "comma-separated atespaces to reconcile")
		interval      = flag.Duration("interval", 10*time.Second, "time between passes")
		idle          = flag.Duration("idle-timeout", 30*time.Second, "suspend a running sandbox idle this long")
		lifetime      = flag.Duration("lifetime", 7*24*time.Hour, "sandbox lifetime from creation; must match the connector")
		retention     = flag.Duration("tombstone-retention", 24*time.Hour, "delete a tombstone this long after its last update")
		metricsAddr   = flag.String("metrics-addr", ":9090", "address of the /metrics and /healthz endpoints")
	)
	flag.Parse()
	logger := slog.New(slog.NewJSONHandler(os.Stdout, nil))

	routerBase, err := url.Parse(*routerURL)
	if err != nil {
		logger.Error("invalid router URL", "err", err)
		os.Exit(2)
	}
	conn, err := substrate.Dial(*apiTarget, tlsfiles.ClientConfig(*trustBundle, "", *apiServerName), *tokenFile)
	if err != nil {
		logger.Error("dial ate-api", "err", err)
		os.Exit(1)
	}
	defer conn.Close()
	routerClient := &http.Client{Transport: &http.Transport{
		TLSClientConfig:     tlsfiles.ClientConfig(*trustBundle, *credentials, *routerName),
		MaxIdleConnsPerHost: 16,
		IdleConnTimeout:     time.Minute,
	}}

	config := reconcile.Config{IdleTimeout: *idle, Lifetime: *lifetime, TombstoneRetention: *retention}
	reconcilers := map[string]*reconcile.Reconciler{}
	for _, atespace := range strings.Split(*atespaces, ",") {
		atespace = strings.TrimSpace(atespace)
		if atespace == "" {
			continue
		}
		reconcilers[atespace] = &reconcile.Reconciler{
			API:    substrate.New(ateapi.NewControlClient(conn), atespace),
			Status: &router.Status{Client: routerClient, Router: routerBase, Atespace: atespace},
			Config: config,
			Now:    time.Now,
		}
	}

	registry := prometheus.NewRegistry()
	registry.MustRegister(actorsGauge, actionsTotal, errorsTotal, passSeconds)
	mux := http.NewServeMux()
	mux.Handle("/metrics", promhttp.HandlerFor(registry, promhttp.HandlerOpts{}))
	mux.HandleFunc("/healthz", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) })
	server := &http.Server{Addr: *metricsAddr, Handler: mux, ReadHeaderTimeout: 10 * time.Second}
	go func() {
		if err := server.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			logger.Error("metrics server", "err", err)
		}
	}()

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer stop()
	logger.Info("controller started", "atespaces", *atespaces, "interval", interval.String(),
		"idleTimeout", idle.String(), "lifetime", lifetime.String(), "tombstoneRetention", retention.String())
	ticker := time.NewTicker(*interval)
	defer ticker.Stop()
	for {
		for atespace, r := range reconcilers {
			runPass(ctx, logger, atespace, r)
		}
		select {
		case <-ctx.Done():
			shutdown, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			_ = server.Shutdown(shutdown)
			cancel()
			return
		case <-ticker.C:
		}
	}
}

func runPass(ctx context.Context, logger *slog.Logger, atespace string, r *reconcile.Reconciler) {
	started := time.Now()
	result, err := r.Pass(ctx)
	passSeconds.WithLabelValues(atespace).Observe(time.Since(started).Seconds())
	for operation, count := range result.Errors {
		errorsTotal.WithLabelValues(atespace, operation).Add(float64(count))
	}
	if err != nil {
		logger.Warn("list failed", "atespace", atespace, "err", err)
		return
	}
	actorsGauge.WithLabelValues(atespace, "all").Set(float64(result.Actors))
	actorsGauge.WithLabelValues(atespace, "running").Set(float64(result.Running))
	actionsTotal.WithLabelValues(atespace, "suspend").Add(float64(result.Suspended))
	actionsTotal.WithLabelValues(atespace, "tombstone").Add(float64(result.Tombstoned))
	actionsTotal.WithLabelValues(atespace, "delete").Add(float64(result.Deleted))
	if result.Suspended+result.Tombstoned+result.Deleted > 0 || len(result.Errors) > 0 {
		logger.Info("pass", "atespace", atespace, "actors", result.Actors, "running", result.Running,
			"suspended", result.Suspended, "tombstoned", result.Tombstoned, "deleted", result.Deleted,
			"errors", result.Errors)
	}
}
