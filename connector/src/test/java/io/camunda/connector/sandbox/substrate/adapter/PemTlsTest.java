package io.camunda.connector.sandbox.substrate.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.StringWriter;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.TrustManagerFactory;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaMiscPEMGenerator;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.openssl.jcajce.JcaPKCS8Generator;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Mutual TLS from rotating PEM files, against a server that requires a client certificate. */
class PemTlsTest {

  @TempDir Path dir;

  private TestPki.Ca serverCa;
  private TestPki.Ca clientCa;
  private HttpsServer server;
  private final List<String> clientSubjects = new ArrayList<>();

  @BeforeEach
  void start() throws Exception {
    serverCa = new TestPki.Ca("servicedns", true);
    clientCa = new TestPki.Ca("podidentity");
    TestPki.Issued serverCert = serverCa.issue("router", "localhost");

    KeyStore serverKeys = KeyStore.getInstance("PKCS12");
    serverKeys.load(null, null);
    serverKeys.setKeyEntry("server", serverCert.keys().getPrivate(), new char[0],
        new X509Certificate[] {serverCert.certificate()});
    KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    kmf.init(serverKeys, new char[0]);
    KeyStore trusted = KeyStore.getInstance("PKCS12");
    trusted.load(null, null);
    trusted.setCertificateEntry("client-ca", clientCa.certificate);
    TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    tmf.init(trusted);
    SSLContext serverContext = SSLContext.getInstance("TLS");
    serverContext.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);

    server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(serverContext) {
      @Override
      public void configure(HttpsParameters params) {
        var sslParams = serverContext.getDefaultSSLParameters();
        sslParams.setNeedClientAuth(true);
        params.setSSLParameters(sslParams);
      }
    });
    server.createContext("/", exchange -> {
      try {
        var peer = (X509Certificate) ((com.sun.net.httpserver.HttpsExchange) exchange).getSSLSession()
            .getPeerCertificates()[0];
        clientSubjects.add(peer.getSubjectX500Principal().getName());
      } catch (SSLPeerUnverifiedException e) {
        clientSubjects.add("none");
      }
      exchange.sendResponseHeaders(204, -1);
      exchange.close();
    });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private URI uri() {
    return URI.create("https://localhost:" + server.getAddress().getPort() + "/");
  }

  private int get(SSLContext context) throws Exception {
    // A new client per request: the JDK client reuses connections, which would hide a certificate rotation.
    HttpClient client = HttpClient.newBuilder().sslContext(context).version(HttpClient.Version.HTTP_1_1).build();
    return client.send(HttpRequest.newBuilder(uri()).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
  }

  @Test
  void presentsAPkcs8CredentialBundleAndTrustsTheServiceCa() throws Exception {
    Path trust = write("trust.pem", TestPki.pem(serverCa.certificate));
    Path credentials = write("credentials.pem", TestPki.pkcs8(clientCa.issue("connector", null)));

    assertThat(get(PemTls.context(trust, credentials))).isEqualTo(204);
    assertThat(clientSubjects).containsExactly("CN=connector");
  }

  @Test
  void readsASec1EcKeyAsWell() throws Exception {
    Path trust = write("trust.pem", TestPki.pem(serverCa.certificate));
    Path credentials = write("credentials.pem", TestPki.sec1(clientCa.issue("connector-sec1", null)));

    assertThat(get(PemTls.context(trust, credentials))).isEqualTo(204);
    assertThat(clientSubjects).containsExactly("CN=connector-sec1");
  }

  @Test
  void presentsARotatedClientCertificateOnceTheResumableSessionExpires() throws Exception {
    Path trust = write("trust.pem", TestPki.pem(serverCa.certificate));
    Path credentials = write("credentials.pem", TestPki.pkcs8(clientCa.issue("first", null)));
    SSLContext context = PemTls.context(trust, credentials, 1);
    get(context);

    Files.writeString(credentials, TestPki.pkcs8(clientCa.issue("second", null)));
    Files.setLastModifiedTime(credentials, FileTime.from(Instant.now().plusSeconds(5)));
    get(context); // Resumes the session of the first handshake.
    Thread.sleep(1_500);
    get(context);

    assertThat(clientSubjects).containsExactly("CN=first", "CN=first", "CN=second");
  }

  @Test
  void capsHowLongASessionCanBeResumed() throws Exception {
    Path trust = write("trust.pem", TestPki.pem(serverCa.certificate));

    assertThat(PemTls.context(trust, null).getClientSessionContext().getSessionTimeout()).isEqualTo(300);
  }

  @Test
  void rejectsAServerOutsideTheTrustBundle() throws Exception {
    Path trust = write("trust.pem", TestPki.pem(new TestPki.Ca("someone-else").certificate));
    Path credentials = write("credentials.pem", TestPki.pkcs8(clientCa.issue("connector", null)));

    assertThatThrownBy(() -> get(PemTls.context(trust, credentials))).isInstanceOf(IOException.class);
    assertThat(clientSubjects).isEmpty();
  }

  @Test
  void trustBundleWithSeveralCertificatesAcceptsAnyOfThem() throws Exception {
    Path trust = write("trust.pem", TestPki.pem(new TestPki.Ca("old").certificate) + TestPki.pem(serverCa.certificate));
    Path credentials = write("credentials.pem", TestPki.pkcs8(clientCa.issue("connector", null)));

    assertThat(get(PemTls.context(trust, credentials))).isEqualTo(204);
  }

  private Path write(String name, String content) throws IOException {
    return Files.writeString(dir.resolve(name), content);
  }
}
