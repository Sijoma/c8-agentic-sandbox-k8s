// Command socket-bridge forwards Slack Socket Mode envelopes to local Camunda
// Inbound Webhook URLs so the Slack-tag BPMN runs on kind without a public tunnel.
// Message content and secrets are never logged.
package main

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/gorilla/websocket"
)

type config struct {
	appToken      string
	signingSecret string
	mentionURL    string
	replyURL      string
	approvalURL   string
}

type envelope struct {
	EnvelopeID string          `json:"envelope_id"`
	Type       string          `json:"type"`
	Payload    json.RawMessage `json:"payload"`
}

type eventWrapper struct {
	EventID string `json:"event_id"`
	// The installation's bot user, to recognise a mention of it in a message event.
	Authorizations []struct {
		UserID string `json:"user_id"`
	} `json:"authorizations"`
	Event struct {
		Type     string `json:"type"`
		Channel  string `json:"channel"`
		User     string `json:"user"`
		BotID    string `json:"bot_id"`
		Subtype  string `json:"subtype"`
		TS       string `json:"ts"`
		ThreadTS string `json:"thread_ts"`
		Text     string `json:"text"`
	} `json:"event"`
}

type interactivePayload struct {
	User struct {
		ID string `json:"id"`
	} `json:"user"`
	Channel struct {
		ID string `json:"id"`
	} `json:"channel"`
	Message struct {
		TS       string `json:"ts"`
		ThreadTS string `json:"thread_ts"`
	} `json:"message"`
	Actions []struct {
		ActionID string `json:"action_id"`
		Value    string `json:"value"`
	} `json:"actions"`
}

type routeDecision struct {
	targetURL string
	body      []byte
}

// router forwards Slack events to the process's webhooks. It keeps no session state: the process correlates events
// by thread, so a restart of the bridge changes nothing. seenMsg only drops Slack's redeliveries of one message.
type router struct {
	cfg     config
	seenMsg map[string]bool
}

func newRouter(cfg config) *router {
	return &router{
		cfg:     cfg,
		seenMsg: make(map[string]bool),
	}
}

// mentionsBot tells whether a message names the app's bot user, so that its message event, which Slack sends besides
// the app_mention, is not forwarded as a second reply.
func (w eventWrapper) mentionsBot() bool {
	for _, a := range w.Authorizations {
		if a.UserID != "" && strings.Contains(w.Event.Text, "<@"+a.UserID+">") {
			return true
		}
	}
	return false
}

func (r *router) route(env envelope) (*routeDecision, error) {
	switch env.Type {
	case "events_api":
		var w eventWrapper
		if err := json.Unmarshal(env.Payload, &w); err != nil {
			return nil, fmt.Errorf("parse events_api payload: %w", err)
		}
		if w.Event.BotID != "" || w.Event.Subtype == "bot_message" {
			return nil, nil
		}
		msgKey := w.Event.Channel + ":" + w.Event.TS
		if w.Event.TS != "" && r.seenMsg[msgKey] {
			return nil, nil
		}
		// Every mention starts or joins the thread's session; the process decides which.
		if w.Event.Type == "app_mention" {
			r.seenMsg[msgKey] = true
			return &routeDecision{targetURL: r.cfg.mentionURL, body: env.Payload}, nil
		}
		// A reply in a thread reaches the thread's session if one runs; a mention of the bot comes as app_mention.
		if w.Event.Type == "message" && w.Event.ThreadTS != "" && !w.mentionsBot() {
			r.seenMsg[msgKey] = true
			return &routeDecision{targetURL: r.cfg.replyURL, body: env.Payload}, nil
		}
		return nil, nil

	case "interactive":
		var p interactivePayload
		if err := json.Unmarshal(env.Payload, &p); err != nil {
			return nil, fmt.Errorf("parse interactive payload: %w", err)
		}
		if len(p.Actions) == 0 {
			return nil, nil
		}
		action := p.Actions[0]
		if action.ActionID != "pr_approve" && action.ActionID != "pr_reject" {
			return nil, nil
		}
		threadTS := p.Message.ThreadTS
		if threadTS == "" {
			threadTS = p.Message.TS
		}
		normalized, err := json.Marshal(map[string]string{
			"threadKey": p.Channel.ID + ":" + threadTS,
			"channel":   p.Channel.ID,
			"threadTs":  threadTS,
			"user":      p.User.ID,
			"decision":  action.Value,
		})
		if err != nil {
			return nil, err
		}
		return &routeDecision{targetURL: r.cfg.approvalURL, body: normalized}, nil

	default:
		return nil, nil
	}
}

func slackSignature(secret string, ts int64, body []byte) string {
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write([]byte("v0:" + strconv.FormatInt(ts, 10) + ":"))
	mac.Write(body)
	return "v0=" + hex.EncodeToString(mac.Sum(nil))
}

func forward(ctx context.Context, client *http.Client, signingSecret string, d *routeDecision) error {
	if d == nil || d.targetURL == "" {
		return nil
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, d.targetURL, bytes.NewReader(d.body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	if signingSecret != "" {
		ts := time.Now().Unix()
		req.Header.Set("X-Slack-Request-Timestamp", strconv.FormatInt(ts, 10))
		req.Header.Set("X-Slack-Signature", slackSignature(signingSecret, ts, d.body))
	}
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
	if resp.StatusCode >= 300 {
		return fmt.Errorf("webhook returned HTTP %d", resp.StatusCode)
	}
	return nil
}

func openSocketURL(ctx context.Context, client *http.Client, appToken string) (string, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, "https://slack.com/api/apps.connections.open", nil)
	if err != nil {
		return "", err
	}
	req.Header.Set("Authorization", "Bearer "+appToken)
	resp, err := client.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	var out struct {
		OK    bool   `json:"ok"`
		URL   string `json:"url"`
		Error string `json:"error"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
		return "", err
	}
	if !out.OK || out.URL == "" {
		return "", fmt.Errorf("apps.connections.open failed: %s", out.Error)
	}
	return out.URL, nil
}

func runOnce(ctx context.Context, client *http.Client, r *router) error {
	wsURL, err := openSocketURL(ctx, client, r.cfg.appToken)
	if err != nil {
		return err
	}
	conn, _, err := websocket.DefaultDialer.DialContext(ctx, wsURL, nil)
	if err != nil {
		return err
	}
	defer conn.Close()
	log.Printf("socket-bridge connected")

	go func() {
		<-ctx.Done()
		_ = conn.Close()
	}()

	for {
		_, msg, err := conn.ReadMessage()
		if err != nil {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			return err
		}
		var env envelope
		if err := json.Unmarshal(msg, &env); err != nil {
			log.Printf("skipping malformed envelope")
			continue
		}
		if env.EnvelopeID != "" {
			if err := conn.WriteJSON(map[string]string{"envelope_id": env.EnvelopeID}); err != nil {
				return fmt.Errorf("ack envelope: %w", err)
			}
		}
		if env.Type == "disconnect" {
			return errors.New("slack requested reconnect")
		}
		decision, err := r.route(env)
		if err != nil {
			log.Printf("route error (%s): %v", env.Type, err)
			continue
		}
		if decision != nil {
			go func(d *routeDecision, kind string) {
				fctx, cancel := context.WithTimeout(ctx, 15*time.Second)
				defer cancel()
				if err := forward(fctx, client, r.cfg.signingSecret, d); err != nil {
					log.Printf("forward error (%s): %v", kind, err)
				}
			}(decision, env.Type)
		}
	}
}

func loadConfig() (config, error) {
	cfg := config{
		appToken:      strings.TrimSpace(os.Getenv("SLACK_APP_TOKEN")),
		signingSecret: strings.TrimSpace(os.Getenv("SLACK_SIGNING_SECRET")),
		mentionURL:    strings.TrimSpace(os.Getenv("WEBHOOK_MENTION_URL")),
		replyURL:      strings.TrimSpace(os.Getenv("WEBHOOK_REPLY_URL")),
		approvalURL:   strings.TrimSpace(os.Getenv("WEBHOOK_APPROVAL_URL")),
	}
	if cfg.appToken == "" || cfg.mentionURL == "" || cfg.replyURL == "" || cfg.approvalURL == "" {
		return cfg, errors.New("SLACK_APP_TOKEN, WEBHOOK_MENTION_URL, WEBHOOK_REPLY_URL, and WEBHOOK_APPROVAL_URL are required")
	}
	return cfg, nil
}

func main() {
	cfg, err := loadConfig()
	if err != nil {
		log.Fatal(err)
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	client := &http.Client{Timeout: 20 * time.Second}
	r := newRouter(cfg)
	for {
		if err := runOnce(ctx, client, r); err != nil {
			if ctx.Err() != nil {
				return
			}
			log.Printf("disconnected (%v), reconnecting in 3s", err)
			select {
			case <-time.After(3 * time.Second):
			case <-ctx.Done():
				return
			}
		}
	}
}
