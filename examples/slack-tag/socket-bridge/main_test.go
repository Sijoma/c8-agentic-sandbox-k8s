package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestRouteEnvelope(t *testing.T) {
	cfg := config{
		mentionURL:  "http://local/mention",
		replyURL:    "http://local/reply",
		approvalURL: "http://local/approval",
	}

	t.Run("top-level app_mention goes to mention webhook", func(t *testing.T) {
		r := newRouter(cfg)
		env := envelope{
			Type:    "events_api",
			Payload: json.RawMessage(`{"event":{"type":"app_mention","channel":"C1","user":"U1","ts":"100.1","text":"hi"}}`),
		}
		got, err := r.route(env)
		if err != nil || got == nil || got.targetURL != cfg.mentionURL {
			t.Fatalf("got (%v, %v), want %s", got, err, cfg.mentionURL)
		}
	})

	// The bridge keeps no session state: Camunda correlates by thread. Every mention goes to the mention webhook, also
	// a second one in a thread, which Camunda routes to the thread's running session or starts a new one with.
	t.Run("every app_mention goes to the mention webhook, also later ones in a thread", func(t *testing.T) {
		r := newRouter(cfg)
		for _, ts := range []string{"100.2", "100.4"} {
			env := envelope{
				Type:    "events_api",
				Payload: json.RawMessage(`{"event":{"type":"app_mention","channel":"C1","user":"U1","ts":"` + ts + `","thread_ts":"100.1","text":"<@UBOT> fix it"}}`),
			}
			got, err := r.route(env)
			if err != nil || got == nil || got.targetURL != cfg.mentionURL {
				t.Fatalf("mention %s: got (%v, %v), want %s", ts, got, err, cfg.mentionURL)
			}
		}
	})

	t.Run("a thread reply goes to the reply webhook without an earlier mention seen by this bridge", func(t *testing.T) {
		r := newRouter(cfg)
		env := envelope{
			Type:    "events_api",
			Payload: json.RawMessage(`{"authorizations":[{"user_id":"UBOT"}],"event":{"type":"message","channel":"C1","user":"U1","ts":"100.3","thread_ts":"100.1","text":"follow up"}}`),
		}
		got, err := r.route(env)
		if err != nil || got == nil || got.targetURL != cfg.replyURL {
			t.Fatalf("got (%v, %v), want %s", got, err, cfg.replyURL)
		}
	})

	// Slack sends a mention in a thread twice, as app_mention and as message; only the app_mention may reach Camunda,
	// in either order, or the session would answer twice.
	t.Run("the message event of a mention in a thread is ignored, before or after its app_mention", func(t *testing.T) {
		r := newRouter(cfg)
		msg := envelope{
			Type:    "events_api",
			Payload: json.RawMessage(`{"authorizations":[{"user_id":"UBOT"}],"event":{"type":"message","channel":"C1","user":"U1","ts":"100.2","thread_ts":"100.1","text":"<@UBOT> fix it"}}`),
		}
		if got, err := r.route(msg); err != nil || got != nil {
			t.Fatalf("message event of a mention: got (%v, %v), want nil", got, err)
		}
		mention := envelope{
			Type:    "events_api",
			Payload: json.RawMessage(`{"authorizations":[{"user_id":"UBOT"}],"event":{"type":"app_mention","channel":"C1","user":"U1","ts":"100.2","thread_ts":"100.1","text":"<@UBOT> fix it"}}`),
		}
		if got, err := r.route(mention); err != nil || got == nil || got.targetURL != cfg.mentionURL {
			t.Fatalf("app_mention after its message event: got (%v, %v), want %s", got, err, cfg.mentionURL)
		}
		if got, err := r.route(msg); err != nil || got != nil {
			t.Fatalf("message event after its app_mention: got (%v, %v), want nil", got, err)
		}
	})

	t.Run("a top-level message without a mention is ignored", func(t *testing.T) {
		r := newRouter(cfg)
		env := envelope{
			Type:    "events_api",
			Payload: json.RawMessage(`{"event":{"type":"message","channel":"C1","user":"U1","ts":"100.5","text":"hello channel"}}`),
		}
		if got, err := r.route(env); err != nil || got != nil {
			t.Fatalf("got (%v, %v), want nil", got, err)
		}
	})

	t.Run("bot messages are ignored", func(t *testing.T) {
		r := newRouter(cfg)
		env := envelope{
			Type:    "events_api",
			Payload: json.RawMessage(`{"event":{"type":"message","bot_id":"B1","channel":"C1","ts":"100.3","thread_ts":"100.1"}}`),
		}
		got, err := r.route(env)
		if err != nil || got != nil {
			t.Fatalf("got (%v, %v), want nil", got, err)
		}
	})

	t.Run("interactive approve normalizes payload", func(t *testing.T) {
		r := newRouter(cfg)
		env := envelope{
			Type: "interactive",
			Payload: json.RawMessage(`{
				"user":{"id":"U9"},
				"channel":{"id":"C1"},
				"message":{"ts":"100.9","thread_ts":"100.1"},
				"actions":[{"action_id":"pr_approve","value":"approve"}]
			}`),
		}
		got, err := r.route(env)
		if err != nil || got == nil || got.targetURL != cfg.approvalURL {
			t.Fatalf("got (%v, %v), want %s", got, err, cfg.approvalURL)
		}
		var body map[string]string
		if err := json.Unmarshal(got.body, &body); err != nil {
			t.Fatal(err)
		}
		if body["threadKey"] != "C1:100.1" || body["decision"] != "approve" {
			t.Fatalf("unexpected normalized payload: %v", body)
		}
	})
}

func TestForwardSignsRequests(t *testing.T) {
	var gotSig, gotTS string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotSig = r.Header.Get("X-Slack-Signature")
		gotTS = r.Header.Get("X-Slack-Request-Timestamp")
		w.WriteHeader(http.StatusOK)
	}))
	defer srv.Close()

	err := forward(context.Background(), srv.Client(), "test-secret", &routeDecision{
		targetURL: srv.URL,
		body:      []byte(`{"ok":true}`),
	})
	if err != nil {
		t.Fatal(err)
	}
	if gotTS == "" || len(gotSig) < 10 || gotSig[:3] != "v0=" {
		t.Fatalf("missing slack signature headers: ts=%q sig=%q", gotTS, gotSig)
	}
}
