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

	t.Run("first app_mention inside an existing thread starts a session and deduplicates message event", func(t *testing.T) {
		r := newRouter(cfg)
		mention := envelope{
			Type:    "events_api",
			Payload: json.RawMessage(`{"event":{"type":"app_mention","channel":"C1","user":"U1","ts":"100.2","thread_ts":"100.1","text":"@camunda-tag fix it"}}`),
		}
		got, err := r.route(mention)
		if err != nil || got == nil || got.targetURL != cfg.mentionURL {
			t.Fatalf("first mention in thread: got (%v, %v), want %s", got, err, cfg.mentionURL)
		}
		dupMsg := envelope{
			Type:    "events_api",
			Payload: json.RawMessage(`{"event":{"type":"message","channel":"C1","user":"U1","ts":"100.2","thread_ts":"100.1","text":"@camunda-tag fix it"}}`),
		}
		got, err = r.route(dupMsg)
		if err != nil || got != nil {
			t.Fatalf("duplicate message event should be ignored, got (%v, %v)", got, err)
		}
		reply := envelope{
			Type:    "events_api",
			Payload: json.RawMessage(`{"event":{"type":"message","channel":"C1","user":"U1","ts":"100.3","thread_ts":"100.1","text":"follow up"}}`),
		}
		got, err = r.route(reply)
		if err != nil || got == nil || got.targetURL != cfg.replyURL {
			t.Fatalf("follow-up reply: got (%v, %v), want %s", got, err, cfg.replyURL)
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
