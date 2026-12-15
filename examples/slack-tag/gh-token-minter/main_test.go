package main

import (
	"bytes"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestMintInstallationToken(t *testing.T) {
	priv, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}

	var gotAuth string
	var gotBody map[string]any
	gh := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/app/installations/999/access_tokens" {
			t.Errorf("unexpected path %s", r.URL.Path)
		}
		gotAuth = r.Header.Get("Authorization")
		if err := json.NewDecoder(r.Body).Decode(&gotBody); err != nil {
			t.Fatal(err)
		}
		w.WriteHeader(http.StatusCreated)
		_ = json.NewEncoder(w).Encode(map[string]string{
			"token":      "ghs_test_token",
			"expires_at": "2026-12-15T12:00:00Z",
		})
	}))
	defer gh.Close()

	cfg := &config{
		appID:          "12345",
		installationID: "999",
		privateKey:     priv,
		apiBaseURL:     gh.URL,
		allowedRepos:   map[string]bool{"sijoma/c8-agentic-sandbox-k8s": true},
		httpClient:     gh.Client(),
		now:            func() time.Time { return time.Unix(1700000000, 0) },
	}
	h := newHandler(cfg)

	t.Run("allowed repo mints scoped token with valid RS256 JWT", func(t *testing.T) {
		req := httptest.NewRequest(http.MethodPost, "/token", bytes.NewBufferString(`{"owner":"Sijoma","repo":"c8-agentic-sandbox-k8s"}`))
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("status=%d body=%s", rec.Code, rec.Body.String())
		}
		var out tokenResponse
		if err := json.NewDecoder(rec.Body).Decode(&out); err != nil {
			t.Fatal(err)
		}
		if out.Token != "ghs_test_token" {
			t.Fatalf("got token %q", out.Token)
		}
		jwt := strings.TrimPrefix(gotAuth, "Bearer ")
		parts := strings.Split(jwt, ".")
		if len(parts) != 3 {
			t.Fatalf("malformed jwt: %q", jwt)
		}
		sig, err := base64.RawURLEncoding.DecodeString(parts[2])
		if err != nil {
			t.Fatal(err)
		}
		digest := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
		if err := rsa.VerifyPKCS1v15(&priv.PublicKey, crypto.SHA256, digest[:], sig); err != nil {
			t.Fatalf("jwt signature invalid: %v", err)
		}
	})

	t.Run("disallowed repo is rejected with 403", func(t *testing.T) {
		req := httptest.NewRequest(http.MethodPost, "/token", bytes.NewBufferString(`{"owner":"other","repo":"secret"}`))
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if rec.Code != http.StatusForbidden {
			t.Fatalf("status=%d, want 403", rec.Code)
		}
	})
}
