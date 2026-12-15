package io.camunda.connector.sandbox.substrate.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.CommandOutcome;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.FileStat;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.PathRejectedException;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.ReadOutcome;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The router client's requests and its mapping of sandboxd and router answers. TLS is covered by PemTlsTest. */
class RouterSandboxdClientTest {

  private HttpServer server;
  private RouterSandboxdClient client;
  private final List<String> requests = new ArrayList<>();
  private final List<String> bodies = new ArrayList<>();
  private int status = 200;
  private String contentType = "application/json";
  private byte[] response = new byte[0];

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", this::handle);
    server.start();
    client = new RouterSandboxdClient(HttpClient.newHttpClient(),
        URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "c8-poc");
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private void handle(HttpExchange exchange) throws IOException {
    requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " target="
        + exchange.getRequestHeaders().getFirst("ate-target-actor"));
    bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    exchange.getResponseHeaders().set("Content-Type", contentType);
    exchange.sendResponseHeaders(status, response.length == 0 ? -1 : response.length);
    if (response.length > 0) {
      exchange.getResponseBody().write(response);
    }
    exchange.close();
  }

  private void answer(int status, String contentType, String body) {
    this.status = status;
    this.contentType = contentType;
    this.response = body.getBytes(StandardCharsets.UTF_8);
  }

  private void sandboxdError(int status, String code) {
    answer(status, "application/json", "{\"code\":\"" + code + "\",\"message\":\"m\"}");
  }

  @Test
  void requestsNameTheActorAndEncodeThePath() {
    answer(204, "text/plain", "");

    client.write("sbx-1", "my dir/ä.txt", "hello".getBytes(StandardCharsets.UTF_8));

    assertThat(requests).containsExactly("PUT /v1/files?path=my+dir%2F%C3%A4.txt target=c8-poc/sbx-1");
    assertThat(bodies).containsExactly("hello");
  }

  @Test
  void execSendsCommandAndTimeoutAndReadsTheResult() {
    answer(200, "application/json", "{\"exitCode\":3,\"output\":\"out\",\"timedOut\":false,\"truncated\":true}");

    CommandOutcome outcome = client.exec("sbx-1", "ls -la", 90);

    assertThat(requests).containsExactly("POST /v1/exec target=c8-poc/sbx-1");
    assertThat(bodies.getFirst()).contains("\"command\":\"ls -la\"").contains("\"timeoutSeconds\":90");
    assertThat(outcome).isEqualTo(new CommandOutcome(3, "out", false, true));
  }

  @Test
  void execTimeoutHasANullExitCode() {
    answer(200, "application/json", "{\"exitCode\":null,\"output\":\"\",\"timedOut\":true,\"truncated\":false}");

    assertThat(client.exec("sbx-1", "sleep 999", 1)).isEqualTo(new CommandOutcome(null, "", true, false));
  }

  @Test
  void statMapsTypesAndErrors() {
    answer(200, "application/json", "{\"type\":\"file\",\"size\":12}");
    assertThat(client.stat("a", "f")).isEqualTo(new FileStat.RegularFile(12));
    answer(200, "application/json", "{\"type\":\"dir\",\"size\":0}");
    assertThat(client.stat("a", "d")).isEqualTo(new FileStat.NotAFile());
    answer(200, "application/json", "{\"type\":\"other\",\"size\":0}");
    assertThat(client.stat("a", "p")).isEqualTo(new FileStat.NotAFile());
    sandboxdError(404, "FILE_NOT_FOUND");
    assertThat(client.stat("a", "m")).isEqualTo(new FileStat.Missing());
    sandboxdError(400, "INVALID_PATH");
    assertThat(client.stat("a", "link")).isEqualTo(new FileStat.Rejected());
  }

  @Test
  void readMapsContentAndErrors() {
    answer(200, "application/octet-stream", "bytes");
    assertThat(((ReadOutcome.Content) client.read("a", "f")).bytes()).asString(StandardCharsets.UTF_8)
        .isEqualTo("bytes");
    sandboxdError(404, "FILE_NOT_FOUND");
    assertThat(client.read("a", "f")).isInstanceOf(ReadOutcome.Missing.class);
    sandboxdError(409, "NOT_A_FILE");
    assertThat(client.read("a", "f")).isInstanceOf(ReadOutcome.NotAFile.class);
    sandboxdError(413, "DOCUMENT_TOO_LARGE");
    assertThat(client.read("a", "f")).isInstanceOf(ReadOutcome.TooLarge.class);
    sandboxdError(400, "INVALID_PATH");
    assertThat(client.read("a", "f")).isInstanceOf(ReadOutcome.Rejected.class);
  }

  @Test
  void writeRejectionsBecomePathRejected() {
    sandboxdError(400, "INVALID_PATH");
    assertThatThrownBy(() -> client.write("a", "link/x", new byte[0])).isInstanceOf(PathRejectedException.class);
    sandboxdError(409, "NOT_A_FILE");
    assertThatThrownBy(() -> client.write("a", "dir", new byte[0])).isInstanceOf(PathRejectedException.class);
  }

  @Test
  void answersThatAreNotFromSandboxdAreUnavailable() {
    // A router 404 for an unknown actor, a parked request that ran out of budget, a gateway error page,
    // and JSON with a code sandboxd never sends.
    List<Runnable> answers = List.of(
        () -> answer(404, "text/plain", "actor not found"),
        () -> answer(503, "text/plain", "no healthy upstream"),
        () -> answer(502, "text/html", "<html>bad gateway</html>"),
        () -> answer(500, "application/json", "{\"code\":\"SOMETHING_ELSE\"}"),
        () -> answer(200, "text/plain", "not json"));
    for (Runnable setUp : answers) {
      setUp.run();
      assertThatThrownBy(() -> client.stat("a", "f")).isInstanceOf(SubstrateUnavailableException.class);
    }
    answer(404, "text/plain", "actor not found");
    assertThatThrownBy(() -> client.read("a", "f")).isInstanceOf(SubstrateUnavailableException.class);
    assertThatThrownBy(() -> client.write("a", "f", new byte[0])).isInstanceOf(SubstrateUnavailableException.class);
    assertThatThrownBy(() -> client.exec("a", "ls", 5)).isInstanceOf(SubstrateUnavailableException.class);
  }

  @Test
  void anUnreachableRouterIsUnavailable() {
    server.stop(0);

    assertThatThrownBy(() -> client.stat("a", "f")).isInstanceOf(SubstrateUnavailableException.class);
  }
}
