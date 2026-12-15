package router_test

import (
	"context"
	"crypto/ecdsa"
	"crypto/ed25519"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"math/big"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"github.com/Sijoma/c8-agentic-sandbox-k8s/controller/internal/router"
	"github.com/Sijoma/c8-agentic-sandbox-k8s/controller/internal/tlsfiles"
)

// ca is a test CA. Substrate's servicedns signer uses Ed25519, so the service CA here does too.
type ca struct {
	cert *x509.Certificate
	key  any
	der  []byte
}

func newCA(t *testing.T, name string, useEd25519 bool) *ca {
	t.Helper()
	var public, private any
	if useEd25519 {
		pub, priv, _ := ed25519.GenerateKey(rand.Reader)
		public, private = pub, priv
	} else {
		priv, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		public, private = &priv.PublicKey, priv
	}
	template := &x509.Certificate{
		SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: name},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour),
		IsCA: true, BasicConstraintsValid: true, KeyUsage: x509.KeyUsageCertSign,
	}
	der, err := x509.CreateCertificate(rand.Reader, template, template, public, private)
	if err != nil {
		t.Fatal(err)
	}
	cert, _ := x509.ParseCertificate(der)
	return &ca{cert: cert, key: private, der: der}
}

// issue returns a PEM credential bundle (key, then chain) and the tls.Certificate.
func (c *ca) issue(t *testing.T, name, dns string, usage x509.ExtKeyUsage) ([]byte, tls.Certificate) {
	t.Helper()
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	template := &x509.Certificate{
		SerialNumber: big.NewInt(time.Now().UnixNano()), Subject: pkix.Name{CommonName: name},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour),
		ExtKeyUsage: []x509.ExtKeyUsage{usage}, KeyUsage: x509.KeyUsageDigitalSignature,
	}
	if dns != "" {
		template.DNSNames = []string{dns}
	}
	der, err := x509.CreateCertificate(rand.Reader, template, c.cert, &key.PublicKey, c.key)
	if err != nil {
		t.Fatal(err)
	}
	keyDER, _ := x509.MarshalPKCS8PrivateKey(key)
	bundle := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: keyDER})
	bundle = append(bundle, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})...)
	pair, err := tls.X509KeyPair(bundle, bundle)
	if err != nil {
		t.Fatal(err)
	}
	return bundle, pair
}

func (c *ca) pem() []byte {
	return pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: c.der})
}

type fakeRouter struct {
	mu       sync.Mutex
	clients  []string
	targets  []string
	handler  func(w http.ResponseWriter)
	server   *httptest.Server
	trustPEM []byte
}

func startRouter(t *testing.T, serviceCA, clientCA *ca) *fakeRouter {
	t.Helper()
	_, serving := serviceCA.issue(t, "router", "atenet-router.ate-system.svc", x509.ExtKeyUsageServerAuth)
	clientPool := x509.NewCertPool()
	clientPool.AddCert(clientCA.cert)
	r := &fakeRouter{trustPEM: serviceCA.pem()}
	r.handler = func(w http.ResponseWriter) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"lastActivity":"2026-12-13T11:58:00Z","busy":false}`))
	}
	r.server = httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		r.mu.Lock()
		r.clients = append(r.clients, req.TLS.PeerCertificates[0].Subject.CommonName)
		r.targets = append(r.targets, req.Method+" "+req.URL.Path+" "+req.Header.Get(router.TargetHeader))
		r.mu.Unlock()
		r.handler(w)
	}))
	r.server.TLS = &tls.Config{
		Certificates: []tls.Certificate{serving},
		ClientAuth:   tls.RequireAndVerifyClientCert,
		ClientCAs:    clientPool,
	}
	r.server.StartTLS()
	t.Cleanup(r.server.Close)
	return r
}

func write(t *testing.T, dir, name string, data []byte) string {
	t.Helper()
	path := filepath.Join(dir, name)
	if err := os.WriteFile(path, data, 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func statusClient(r *fakeRouter, trust, credentials string) *router.Status {
	base, _ := url.Parse(r.server.URL)
	// A fresh transport per client, so no connection is reused across a rotation.
	transport := &http.Transport{TLSClientConfig: tlsfiles.ClientConfig(trust, credentials, "atenet-router.ate-system.svc")}
	return &router.Status{Client: &http.Client{Transport: transport}, Router: base, Atespace: "c8-poc"}
}

func TestStatusOverMutualTLSWithAnEd25519ServiceCA(t *testing.T) {
	serviceCA, clientCA := newCA(t, "servicedns", true), newCA(t, "podidentity", false)
	r := startRouter(t, serviceCA, clientCA)
	dir := t.TempDir()
	bundle, _ := clientCA.issue(t, "sandbox-controller", "", x509.ExtKeyUsageClientAuth)

	activity, err := statusClient(r, write(t, dir, "ca.pem", r.trustPEM), write(t, dir, "cred.pem", bundle)).
		Status(context.Background(), "sbx-1")

	if err != nil {
		t.Fatal(err)
	}
	if activity.Busy || !activity.LastActivity.Equal(time.Date(2026, 12, 13, 11, 58, 0, 0, time.UTC)) {
		t.Fatalf("activity = %+v", activity)
	}
	if r.targets[0] != "GET /v1/status c8-poc/sbx-1" || r.clients[0] != "sandbox-controller" {
		t.Fatalf("targets=%v clients=%v", r.targets, r.clients)
	}
}

func TestPresentsARotatedClientCertificate(t *testing.T) {
	serviceCA, clientCA := newCA(t, "servicedns", true), newCA(t, "podidentity", false)
	r := startRouter(t, serviceCA, clientCA)
	dir := t.TempDir()
	first, _ := clientCA.issue(t, "first", "", x509.ExtKeyUsageClientAuth)
	trust, cred := write(t, dir, "ca.pem", r.trustPEM), write(t, dir, "cred.pem", first)
	tlsConfig := tlsfiles.ClientConfig(trust, cred, "atenet-router.ate-system.svc")
	base, _ := url.Parse(r.server.URL)
	call := func() {
		// A new transport per call forces a handshake; the tls.Config, and its cached files, are shared.
		client := &http.Client{Transport: &http.Transport{TLSClientConfig: tlsConfig}}
		if _, err := (&router.Status{Client: client, Router: base, Atespace: "c8-poc"}).Status(context.Background(), "a"); err != nil {
			t.Fatal(err)
		}
	}
	call()

	second, _ := clientCA.issue(t, "second", "", x509.ExtKeyUsageClientAuth)
	write(t, dir, "cred.pem", second)
	_ = os.Chtimes(cred, time.Now().Add(5*time.Second), time.Now().Add(5*time.Second))
	call()

	if len(r.clients) != 2 || r.clients[0] != "first" || r.clients[1] != "second" {
		t.Fatalf("clients = %v", r.clients)
	}
}

func TestRejectsARouterOutsideTheTrustBundleOrWithAnotherName(t *testing.T) {
	serviceCA, clientCA := newCA(t, "servicedns", true), newCA(t, "podidentity", false)
	r := startRouter(t, serviceCA, clientCA)
	dir := t.TempDir()
	bundle, _ := clientCA.issue(t, "c", "", x509.ExtKeyUsageClientAuth)
	cred := write(t, dir, "cred.pem", bundle)

	other := write(t, dir, "other.pem", newCA(t, "other", true).pem())
	if _, err := statusClient(r, other, cred).Status(context.Background(), "a"); err == nil {
		t.Fatal("want an error for an untrusted router")
	}
	base, _ := url.Parse(r.server.URL)
	wrongName := &http.Client{Transport: &http.Transport{
		TLSClientConfig: tlsfiles.ClientConfig(write(t, dir, "ca.pem", r.trustPEM), cred, "impostor.ate-system.svc"),
	}}
	if _, err := (&router.Status{Client: wrongName, Router: base, Atespace: "c8-poc"}).Status(context.Background(), "a"); err == nil {
		t.Fatal("want an error for a certificate with another name")
	}
	if len(r.targets) != 0 {
		t.Fatalf("requests reached the router: %v", r.targets)
	}
}

func TestAnswersThatAreNotASandboxdStatusAreErrors(t *testing.T) {
	serviceCA, clientCA := newCA(t, "servicedns", true), newCA(t, "podidentity", false)
	r := startRouter(t, serviceCA, clientCA)
	dir := t.TempDir()
	bundle, _ := clientCA.issue(t, "c", "", x509.ExtKeyUsageClientAuth)
	client := statusClient(r, write(t, dir, "ca.pem", r.trustPEM), write(t, dir, "cred.pem", bundle))

	answers := map[string]func(http.ResponseWriter){
		"503 page": func(w http.ResponseWriter) {
			w.Header().Set("Content-Type", "text/plain")
			w.WriteHeader(http.StatusServiceUnavailable)
			_, _ = w.Write([]byte("no worker has room"))
		},
		"200 text": func(w http.ResponseWriter) { _, _ = w.Write([]byte("ok")) },
		"200 json without fields": func(w http.ResponseWriter) {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{}`))
		},
		"404 json error": func(w http.ResponseWriter) {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte(`{"code":"NOT_FOUND"}`))
		},
	}
	for name, answer := range answers {
		r.handler = answer
		if _, err := client.Status(context.Background(), "a"); err == nil {
			t.Errorf("%s: want an error, a router answer must never read as an idle sandbox", name)
		}
	}
}
