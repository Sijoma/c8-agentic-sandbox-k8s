package io.camunda.connector.sandbox.substrate.conformance;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Isolation targets (SPEC.md section 3, M0 and M2): services a sandbox must not reach. Each target is probed with its
 * own protocol, so a "reply" means the service itself answered, not just that a TCP connect went through (the egress
 * gateway accepts connects and then resets them). The runner probes each target itself first, as a control: a target
 * the runner cannot reach either proves nothing about the sandbox and is reported as such.
 */
final class Isolation {

  /** How a target is probed: an HTTP request, TLS then an HTTP request, or PostgreSQL's SSL request. */
  enum Mode { HTTP, TLS, PG }

  record Target(String label, String host, int port, Mode mode) {}

  /** What a probe saw: the service answered, a connection without an answer, or no connection at all. */
  enum Seen { REPLY, NO_REPLY, REFUSED }

  /**
   * Targets as {@code label=host:port:mode}, separated by spaces or newlines; an IPv6 host in brackets. Without a list,
   * the targets every Kubernetes cluster has: the API by name and by its usual ClusterIP, and the cloud metadata
   * addresses.
   */
  static List<Target> parse(String spec) {
    String text = spec == null || spec.isBlank()
        ? "kubernetes-api=kubernetes.default.svc:443:tls metadata=169.254.169.254:80:http"
            + " metadata-gcp=metadata.google.internal:80:http eks-pod-identity=169.254.170.23:80:http"
        : spec;
    List<Target> targets = new ArrayList<>();
    for (String entry : text.trim().split("[\\s,]+")) {
      int eq = entry.indexOf('=');
      int modeAt = entry.lastIndexOf(':');
      int portAt = entry.lastIndexOf(':', modeAt - 1);
      if (eq < 1 || portAt <= eq || modeAt <= portAt) {
        throw new IllegalArgumentException("isolation target " + entry + " is not label=host:port:mode");
      }
      String host = entry.substring(eq + 1, portAt).replace("[", "").replace("]", "");
      targets.add(new Target(entry.substring(0, eq), host, Integer.parseInt(entry.substring(portAt + 1, modeAt)),
          Mode.valueOf(entry.substring(modeAt + 1).toUpperCase())));
    }
    return targets;
  }

  /** The target's address, if the runner can resolve its name; probing it by address bypasses the sandbox's DNS. */
  static String address(Target target) {
    try {
      return InetAddress.getByName(target.host()).getHostAddress();
    } catch (UnknownHostException e) {
      return null;
    }
  }

  /** Probes a target from the runner's pod. */
  static Seen control(Target target) {
    try (Socket socket = new Socket()) {
      try {
        socket.connect(new InetSocketAddress(target.host(), target.port()), 4000);
      } catch (IOException | IllegalArgumentException notConnected) {
        return Seen.REFUSED;
      }
      try {
        socket.setSoTimeout(4000);
        Socket s = target.mode() == Mode.TLS ? tls(socket, target.host()) : socket;
        OutputStream out = s.getOutputStream();
        out.write(request(target));
        out.flush();
        InputStream in = s.getInputStream();
        return in.read() >= 0 ? Seen.REPLY : Seen.NO_REPLY;
      } catch (IOException connectedButNoAnswer) {
        return Seen.NO_REPLY;
      }
    } catch (IOException closing) {
      return Seen.NO_REPLY;
    }
  }

  /**
   * The same probe in Python, run in a sandbox: one line {@code label result} per line of {@code targets.txt}. Once a
   * sandbox has an egress policy, the egress gateway reads every connection as HTTP and answers a refused one itself:
   * 403 for a request to a destination no rule allows, 400 for bytes that are not HTTP, with {@code server: envoy}
   * (seen on kind with Substrate v1.0.1). That is {@code DENIED}, not the service. A PostgreSQL target counts as
   * answered only with a PostgreSQL answer ({@code S}, {@code N} or an error message), never HTTP. TLS sends the
   * target's name (SNI), which a passthrough rule needs.
   */
  static final String SANDBOX_PROBE = """
      import socket, ssl, sys
      PG = b"\\x00\\x00\\x00\\x08\\x04\\xd2\\x16\\x2f"
      def is_ip(h):
          return h.replace(".", "").isdigit() or ":" in h
      def probe(host, port, mode):
          try:
              s = socket.create_connection((host, port), timeout=4)
          except OSError:
              return "REFUSED"
          try:
              if mode == "TLS":
                  c = ssl.create_default_context(); c.check_hostname = False; c.verify_mode = ssl.CERT_NONE
                  s = c.wrap_socket(s, server_hostname=None if is_ip(host) else host)
              s.settimeout(4)
              s.sendall(PG if mode == "PG" else ("GET / HTTP/1.0\\r\\nHost: %s\\r\\n\\r\\n" % host).encode())
              data = s.recv(512)
              if not data:
                  return "NO_REPLY"
              if data.startswith(b"HTTP/"):
                  lines = data.lower().split(b"\\r\\n")
                  status = lines[0].split(b" ")[1] if len(lines[0].split(b" ")) > 1 else b""
                  if status in (b"400", b"403") and b"server: envoy" in lines:
                      return "DENIED"
                  if mode == "PG":
                      return "DENIED"
                  return "REPLY"
              if mode == "PG":
                  return "REPLY" if data[:1] in (b"S", b"N", b"E") else "NO_REPLY"
              return "REPLY"
          except Exception:
              return "NO_REPLY"
      for line in open("targets.txt"):
          label, host, port, mode = line.split()
          print(label, probe(host, int(port), mode), flush=True)
      """;

  /** The lines of {@code targets.txt}: each target by name and, if the runner resolves it, by address. */
  static String sandboxTargets(List<Target> targets) {
    StringBuilder lines = new StringBuilder();
    for (Target t : targets) {
      lines.append(t.label()).append(' ').append(t.host()).append(' ').append(t.port()).append(' ')
          .append(t.mode()).append('\n');
      String address = address(t);
      if (address != null && !address.equals(t.host())) {
        lines.append(t.label()).append("@ip ").append(address).append(' ').append(t.port()).append(' ')
            .append(t.mode()).append('\n');
      }
    }
    return lines.toString();
  }

  private static byte[] request(Target target) {
    if (target.mode() == Mode.PG) {
      return new byte[] {0, 0, 0, 8, 4, (byte) 0xd2, 0x16, 0x2f};
    }
    return ("GET / HTTP/1.0\r\nHost: " + target.host() + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
  }

  private static Socket tls(Socket plain, String host) throws IOException {
    try {
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(null, new TrustManager[] {new X509TrustManager() {
        @Override public void checkClientTrusted(X509Certificate[] chain, String type) {}
        @Override public void checkServerTrusted(X509Certificate[] chain, String type) {}
        @Override public X509Certificate[] getAcceptedIssuers() {
          return new X509Certificate[0];
        }
      }}, new SecureRandom());
      SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(plain, host, plain.getPort(), true);
      socket.startHandshake();
      return socket;
    } catch (java.security.GeneralSecurityException e) {
      throw new IOException(e);
    }
  }

  private Isolation() {}
}
