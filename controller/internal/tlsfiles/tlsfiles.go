// Package tlsfiles builds TLS configuration from PEM files that Kubernetes mounts and rotates: a trust bundle and a
// credential bundle (private key and certificate chain). Both are read again when their modification time changes.
package tlsfiles

import (
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"os"
	"sync"
	"time"
)

// reloading caches a value derived from a file until the file's modification time changes. It keeps the last good
// value while a rotation is half written.
type reloading[T any] struct {
	path  string
	parse func([]byte) (T, error)

	mu       sync.Mutex
	modified time.Time
	value    T
	loaded   bool
}

func (r *reloading[T]) get() (T, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	info, err := os.Stat(r.path)
	if err == nil && r.loaded && info.ModTime().Equal(r.modified) {
		return r.value, nil
	}
	if err == nil {
		var data []byte
		if data, err = os.ReadFile(r.path); err == nil {
			var value T
			if value, err = r.parse(data); err == nil {
				r.value, r.modified, r.loaded = value, info.ModTime(), true
				return value, nil
			}
		}
	}
	if r.loaded {
		return r.value, nil
	}
	var zero T
	return zero, fmt.Errorf("read %s: %w", r.path, err)
}

func parsePool(data []byte) (*x509.CertPool, error) {
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(data) {
		return nil, errors.New("no certificate in the trust bundle")
	}
	return pool, nil
}

func parseKeyPair(data []byte) (*tls.Certificate, error) {
	// The credential bundle holds the key and the chain in one file.
	cert, err := tls.X509KeyPair(data, data)
	if err != nil {
		return nil, err
	}
	return &cert, nil
}

// ClientConfig verifies the server against the trust bundle with serverName, and presents the credential bundle if
// credentialBundle is not empty. Both files are read again when they change.
//
// Verification is done in VerifyConnection against the current pool, because tls.Config.RootCAs is fixed once set.
// Session resumption is off (no ClientSessionCache), so every connection presents the current certificate.
func ClientConfig(trustBundle, credentialBundle, serverName string) *tls.Config {
	roots := &reloading[*x509.CertPool]{path: trustBundle, parse: parsePool}
	config := &tls.Config{
		MinVersion: tls.VersionTLS12,
		ServerName: serverName,
		// Checked in VerifyConnection below, against the reloaded trust bundle.
		InsecureSkipVerify: true, //nolint:gosec
		VerifyConnection: func(state tls.ConnectionState) error {
			pool, err := roots.get()
			if err != nil {
				return err
			}
			if len(state.PeerCertificates) == 0 {
				return errors.New("server presented no certificate")
			}
			intermediates := x509.NewCertPool()
			for _, cert := range state.PeerCertificates[1:] {
				intermediates.AddCert(cert)
			}
			_, err = state.PeerCertificates[0].Verify(x509.VerifyOptions{
				DNSName:       serverName,
				Roots:         pool,
				Intermediates: intermediates,
			})
			return err
		},
	}
	if credentialBundle != "" {
		keys := &reloading[*tls.Certificate]{path: credentialBundle, parse: parseKeyPair}
		config.GetClientCertificate = func(*tls.CertificateRequestInfo) (*tls.Certificate, error) {
			return keys.get()
		}
	}
	return config
}
