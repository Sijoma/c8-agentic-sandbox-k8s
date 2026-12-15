package io.camunda.connector.sandbox.substrate.adapter;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Principal;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;

/**
 * TLS from PEM files that Kubernetes mounts and rotates: a trust bundle (a ClusterTrustBundle projection) and an
 * optional credential bundle with a private key and its certificate chain (a podCertificate projection). Both are read
 * again when their modification time changes.
 */
public final class PemTls {

  private static final char[] NO_PASSWORD = new char[0];

  private PemTls() {}

  /**
   * How long a TLS session may be resumed. A resumed session reuses the certificate of its first handshake and does
   * not read the credential file, so this bounds how long a rotated certificate stays unused. The JDK default is 24
   * hours, longer than a pod certificate lives.
   */
  static final int SESSION_TIMEOUT_SECONDS = 300;

  /** An SSL context that trusts {@code trustBundle} and, if {@code credentialBundle} is set, presents it. */
  public static SSLContext context(Path trustBundle, Path credentialBundle) {
    return context(trustBundle, credentialBundle, SESSION_TIMEOUT_SECONDS);
  }

  static SSLContext context(Path trustBundle, Path credentialBundle, int sessionTimeoutSeconds) {
    try {
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(
          credentialBundle == null ? null : new X509ExtendedKeyManager[] {new ReloadingKeyManager(credentialBundle)},
          new X509ExtendedTrustManager[] {new ReloadingTrustManager(trustBundle)},
          null);
      context.getClientSessionContext().setSessionTimeout(sessionTimeoutSeconds);
      return context;
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("cannot build the TLS context", e);
    }
  }

  /** A trust manager over {@code trustBundle} that reads the file again when it changes. */
  public static X509ExtendedTrustManager trustManager(Path trustBundle) {
    return new ReloadingTrustManager(trustBundle);
  }

  static List<X509Certificate> readCertificates(String pem) throws IOException, CertificateException {
    List<X509Certificate> certificates = new ArrayList<>();
    JcaX509CertificateConverter converter = new JcaX509CertificateConverter();
    try (PEMParser parser = new PEMParser(new StringReader(pem))) {
      for (Object item = parser.readObject(); item != null; item = parser.readObject()) {
        if (item instanceof X509CertificateHolder holder) {
          certificates.add(converter.getCertificate(holder));
        }
      }
    }
    return certificates;
  }

  static PrivateKey readPrivateKey(String pem) throws IOException {
    JcaPEMKeyConverter converter = new JcaPEMKeyConverter();
    try (Reader reader = new StringReader(pem); PEMParser parser = new PEMParser(reader)) {
      for (Object item = parser.readObject(); item != null; item = parser.readObject()) {
        if (item instanceof PrivateKeyInfo info) {
          return converter.getPrivateKey(info);
        }
        if (item instanceof PEMKeyPair pair) {
          // SEC1 ("EC PRIVATE KEY") may omit the public key, so convert the private part only.
          return converter.getPrivateKey(pair.getPrivateKeyInfo());
        }
      }
    }
    throw new IOException("no private key in the credential bundle");
  }

  /** Caches a value derived from a file until the file's modification time changes. */
  private abstract static class Reloading<T> {
    private final Path file;
    private FileTime loadedAt;
    private T value;

    Reloading(Path file) {
      this.file = Objects.requireNonNull(file);
    }

    synchronized T get() {
      try {
        FileTime modified = Files.getLastModifiedTime(file);
        if (value == null || !modified.equals(loadedAt)) {
          value = load(Files.readString(file));
          loadedAt = modified;
        }
        return value;
      } catch (IOException | GeneralSecurityException e) {
        if (value != null) {
          return value; // Keep the last good value while a rotation is half written.
        }
        throw new IllegalStateException("cannot read " + file, e);
      }
    }

    abstract T load(String pem) throws IOException, GeneralSecurityException;
  }

  private static final class ReloadingTrustManager extends X509ExtendedTrustManager {
    private final Reloading<X509ExtendedTrustManager> delegate;

    ReloadingTrustManager(Path trustBundle) {
      delegate = new Reloading<>(trustBundle) {
        @Override
        X509ExtendedTrustManager load(String pem) throws IOException, GeneralSecurityException {
          KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
          store.load(null, null);
          List<X509Certificate> certificates = readCertificates(pem);
          if (certificates.isEmpty()) {
            throw new CertificateException("no certificate in the trust bundle");
          }
          for (int i = 0; i < certificates.size(); i++) {
            store.setCertificateEntry("ca-" + i, certificates.get(i));
          }
          TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
          factory.init(store);
          return (X509ExtendedTrustManager) factory.getTrustManagers()[0];
        }
      };
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      delegate.get().checkServerTrusted(chain, authType, socket);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      delegate.get().checkServerTrusted(chain, authType, engine);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
      delegate.get().checkServerTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      throw new CertificateException("client authentication is not used");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      throw new CertificateException("client authentication is not used");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
      throw new CertificateException("client authentication is not used");
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return delegate.get().getAcceptedIssuers();
    }
  }

  private static final class ReloadingKeyManager extends X509ExtendedKeyManager {
    private static final String ALIAS = "client";
    private final Reloading<X509ExtendedKeyManager> delegate;

    ReloadingKeyManager(Path credentialBundle) {
      delegate = new Reloading<>(credentialBundle) {
        @Override
        X509ExtendedKeyManager load(String pem) throws IOException, GeneralSecurityException {
          List<X509Certificate> chain = readCertificates(pem);
          if (chain.isEmpty()) {
            throw new CertificateException("no certificate in the credential bundle");
          }
          KeyStore store = KeyStore.getInstance("PKCS12");
          store.load(null, null);
          store.setKeyEntry(ALIAS, readPrivateKey(pem), NO_PASSWORD, chain.toArray(new X509Certificate[0]));
          KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
          factory.init(store, NO_PASSWORD);
          return (X509ExtendedKeyManager) factory.getKeyManagers()[0];
        }
      };
    }

    @Override
    public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) {
      return ALIAS;
    }

    @Override
    public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
      return ALIAS;
    }

    @Override
    public X509Certificate[] getCertificateChain(String alias) {
      return delegate.get().getCertificateChain(alias);
    }

    @Override
    public PrivateKey getPrivateKey(String alias) {
      return delegate.get().getPrivateKey(alias);
    }

    @Override
    public String[] getClientAliases(String keyType, Principal[] issuers) {
      return new String[] {ALIAS};
    }

    @Override
    public String[] getServerAliases(String keyType, Principal[] issuers) {
      return new String[0];
    }

    @Override
    public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
      return null;
    }
  }
}
