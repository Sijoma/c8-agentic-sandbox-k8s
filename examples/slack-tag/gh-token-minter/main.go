// gh-token-minter mints short-lived, single-repo GitHub App installation tokens
// for the Camunda slack-tag process after human approval.
//
// It runs cluster-internal only (no public ingress), holds the GitHub App RSA
// private key outside every sandbox, and never logs minted tokens or keys.
package main

import (
	"bytes"
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"strings"
	"time"
)

type config struct {
	appID          string
	installationID string
	privateKey     *rsa.PrivateKey
	apiBaseURL     string
	listenAddr     string
	allowedRepos   map[string]bool
	httpClient     *http.Client
	now            func() time.Time
}

type tokenRequest struct {
	Owner       string            `json:"owner"`
	Repo        string            `json:"repo"`
	Permissions map[string]string `json:"permissions,omitempty"`
}

type tokenResponse struct {
	Token     string `json:"token"`
	ExpiresAt string `json:"expires_at"`
}

func main() {
	cfg, err := loadConfig()
	if err != nil {
		log.Fatal(err)
	}
	mux := newHandler(cfg)
	srv := &http.Server{
		Addr:              cfg.listenAddr,
		Handler:           mux,
		ReadHeaderTimeout: 10 * time.Second,
	}
	log.Printf("gh-token-minter listening on %s (app=%s installation=%s)", cfg.listenAddr, cfg.appID, cfg.installationID)
	log.Fatal(srv.ListenAndServe())
}

func loadConfig() (*config, error) {
	appID := strings.TrimSpace(os.Getenv("GITHUB_APP_ID"))
	instID := strings.TrimSpace(os.Getenv("GITHUB_INSTALLATION_ID"))
	keyPEM := os.Getenv("GITHUB_APP_PRIVATE_KEY")
	if keyPEM == "" {
		if keyFile := os.Getenv("GITHUB_APP_PRIVATE_KEY_FILE"); keyFile != "" {
			b, err := os.ReadFile(keyFile)
			if err != nil {
				return nil, fmt.Errorf("read GITHUB_APP_PRIVATE_KEY_FILE: %w", err)
			}
			keyPEM = string(b)
		}
	}
	if appID == "" || instID == "" || strings.TrimSpace(keyPEM) == "" {
		return nil, errors.New("GITHUB_APP_ID, GITHUB_INSTALLATION_ID, and GITHUB_APP_PRIVATE_KEY (or _FILE) are required")
	}
	priv, err := parseRSAPrivateKey([]byte(keyPEM))
	if err != nil {
		return nil, fmt.Errorf("parse private key: %w", err)
	}
	apiBase := strings.TrimRight(os.Getenv("GITHUB_API_URL"), "/")
	if apiBase == "" {
		apiBase = "https://api.github.com"
	}
	listen := os.Getenv("LISTEN_ADDR")
	if listen == "" {
		listen = ":8080"
	}
	allowed := map[string]bool{}
	for _, r := range strings.Split(os.Getenv("ALLOWED_REPOS"), ",") {
		r = strings.TrimSpace(r)
		if r != "" {
			allowed[strings.ToLower(r)] = true
		}
	}
	return &config{
		appID:          appID,
		installationID: instID,
		privateKey:     priv,
		apiBaseURL:     apiBase,
		listenAddr:     listen,
		allowedRepos:   allowed,
		httpClient:     &http.Client{Timeout: 15 * time.Second},
		now:            time.Now,
	}, nil
}

func parseRSAPrivateKey(pemBytes []byte) (*rsa.PrivateKey, error) {
	block, _ := pem.Decode(pemBytes)
	if block == nil {
		return nil, errors.New("no PEM block found")
	}
	if key, err := x509.ParsePKCS1PrivateKey(block.Bytes); err == nil {
		return key, nil
	}
	parsed, err := x509.ParsePKCS8PrivateKey(block.Bytes)
	if err != nil {
		return nil, err
	}
	key, ok := parsed.(*rsa.PrivateKey)
	if !ok {
		return nil, errors.New("PEM key is not RSA")
	}
	return key, nil
}

func signAppJWT(appID string, key *rsa.PrivateKey, now time.Time) (string, error) {
	header := base64.RawURLEncoding.EncodeToString([]byte(`{"alg":"RS256","typ":"JWT"}`))
	claims, err := json.Marshal(map[string]any{
		"iat": now.Add(-60 * time.Second).Unix(),
		"exp": now.Add(5 * time.Minute).Unix(),
		"iss": appID,
	})
	if err != nil {
		return "", err
	}
	signingInput := header + "." + base64.RawURLEncoding.EncodeToString(claims)
	digest := sha256.Sum256([]byte(signingInput))
	sig, err := rsa.SignPKCS1v15(rand.Reader, key, crypto.SHA256, digest[:])
	if err != nil {
		return "", err
	}
	return signingInput + "." + base64.RawURLEncoding.EncodeToString(sig), nil
}

func newHandler(cfg *config) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte("ok\n"))
	})
	mux.HandleFunc("POST /token", func(w http.ResponseWriter, r *http.Request) {
		var req tokenRequest
		if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&req); err != nil {
			http.Error(w, "invalid json", http.StatusBadRequest)
			return
		}
		req.Owner = strings.TrimSpace(req.Owner)
		req.Repo = strings.TrimSpace(req.Repo)
		if req.Owner == "" || req.Repo == "" || strings.ContainsAny(req.Repo, "/\\ ") {
			http.Error(w, "owner and repo are required", http.StatusBadRequest)
			return
		}
		full := strings.ToLower(req.Owner + "/" + req.Repo)
		if len(cfg.allowedRepos) > 0 && !cfg.allowedRepos[full] {
			http.Error(w, "repository not allowed", http.StatusForbidden)
			return
		}
		perms := req.Permissions
		if len(perms) == 0 {
			perms = map[string]string{"contents": "write", "pull_requests": "write"}
		}
		tok, err := mintInstallationToken(r.Context(), cfg, req.Repo, perms)
		if err != nil {
			log.Printf("mint token failed for %s: %v", full, err)
			http.Error(w, "failed to mint installation token", http.StatusBadGateway)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(tok)
	})
	return mux
}

func mintInstallationToken(ctx context.Context, cfg *config, repo string, perms map[string]string) (*tokenResponse, error) {
	jwt, err := signAppJWT(cfg.appID, cfg.privateKey, cfg.now())
	if err != nil {
		return nil, fmt.Errorf("sign jwt: %w", err)
	}
	payload, err := json.Marshal(map[string]any{
		"repositories": []string{repo},
		"permissions":  perms,
	})
	if err != nil {
		return nil, err
	}
	url := fmt.Sprintf("%s/app/installations/%s/access_tokens", cfg.apiBaseURL, cfg.installationID)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, url, bytes.NewReader(payload))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Authorization", "Bearer "+jwt)
	req.Header.Set("Accept", "application/vnd.github+json")
	req.Header.Set("X-GitHub-Api-Version", "2022-11-28")
	req.Header.Set("Content-Type", "application/json")

	resp, err := cfg.httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusCreated {
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
		return nil, fmt.Errorf("github api %d: %s", resp.StatusCode, strings.TrimSpace(string(body)))
	}
	var out tokenResponse
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
		return nil, err
	}
	if out.Token == "" {
		return nil, errors.New("empty token in github response")
	}
	return &out, nil
}
