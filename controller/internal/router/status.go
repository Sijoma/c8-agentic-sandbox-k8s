// Package router implements reconcile.Status: sandboxd's GET /v1/status through atenet-router.
package router

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"mime"
	"net/http"
	"net/url"
	"time"

	"github.com/Sijoma/c8-agentic-sandbox-k8s/controller/internal/reconcile"
)

// TargetHeader names the actor a request is for, as <atespace>/<actor>.
const TargetHeader = "ate-target-actor"

// Status reads sandboxd status through the router.
type Status struct {
	Client   *http.Client
	Router   *url.URL
	Atespace string
}

// Status returns the actor's activity. Any answer that is not sandboxd's JSON status is an error, so a router error
// page is never read as an idle sandbox.
func (s *Status) Status(ctx context.Context, name string) (reconcile.Activity, error) {
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, s.Router.JoinPath("/v1/status").String(), nil)
	if err != nil {
		return reconcile.Activity{}, err
	}
	request.Header.Set(TargetHeader, s.Atespace+"/"+name)
	response, err := s.Client.Do(request)
	if err != nil {
		return reconcile.Activity{}, err
	}
	defer response.Body.Close()
	body, err := io.ReadAll(io.LimitReader(response.Body, 64<<10))
	if err != nil {
		return reconcile.Activity{}, err
	}
	mediaType, _, _ := mime.ParseMediaType(response.Header.Get("Content-Type"))
	if response.StatusCode != http.StatusOK || mediaType != "application/json" {
		return reconcile.Activity{}, fmt.Errorf("status of %s: HTTP %d %s is not a sandboxd answer",
			name, response.StatusCode, mediaType)
	}
	var answer struct {
		LastActivity *time.Time `json:"lastActivity"`
		Busy         *bool      `json:"busy"`
	}
	if err := json.Unmarshal(body, &answer); err != nil || answer.LastActivity == nil || answer.Busy == nil {
		return reconcile.Activity{}, fmt.Errorf("status of %s: not a sandboxd status", name)
	}
	return reconcile.Activity{LastActivity: *answer.LastActivity, Busy: *answer.Busy}, nil
}
