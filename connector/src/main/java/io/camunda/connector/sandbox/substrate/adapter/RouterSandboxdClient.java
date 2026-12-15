package io.camunda.connector.sandbox.substrate.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.CommandOutcome;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.FileStat;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.PathRejectedException;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.ReadOutcome;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * {@link SandboxdClient} over HTTP through atenet-router. Every request carries {@code ate-target-actor:
 * <atespace>/<actor>}; the router resumes a suspended actor on the way.
 *
 * <p>Only a JSON body with a sandboxd error code counts as a sandboxd answer. Anything else (a router error, a parked
 * request that ran out of budget, a timeout) is {@link SubstrateUnavailableException}.
 */
public final class RouterSandboxdClient implements SandboxdClient {

  static final String TARGET_HEADER = "ate-target-actor";
  private static final Set<String> SANDBOXD_CODES =
      Set.of("INVALID_REQUEST", "INVALID_PATH", "FILE_NOT_FOUND", "NOT_A_FILE", "DOCUMENT_TOO_LARGE");
  private static final Duration FILE_TIMEOUT = Duration.ofMinutes(2);
  // A command runs up to its timeout, plus the 2 s kill grace, plus resume and transfer.
  private static final Duration EXEC_MARGIN = Duration.ofSeconds(60);

  private final HttpClient http;
  private final URI router;
  private final String atespace;
  private final ObjectMapper json = new ObjectMapper();

  public RouterSandboxdClient(HttpClient http, URI router, String atespace) {
    this.http = Objects.requireNonNull(http);
    this.router = Objects.requireNonNull(router);
    this.atespace = Objects.requireNonNull(atespace);
  }

  @Override
  public void write(String actor, String path, byte[] content) {
    HttpResponse<byte[]> response = send(actor,
        request(actor, "/v1/files", path, FILE_TIMEOUT).PUT(HttpRequest.BodyPublishers.ofByteArray(content)));
    if (response.statusCode() == 204) {
      return;
    }
    // A directory at the path is as unusable for an input as a path outside the workspace.
    String code = sandboxdCode(response).orElseThrow(() -> unavailable("write", response));
    if (code.equals("INVALID_PATH") || code.equals("NOT_A_FILE")) {
      throw new PathRejectedException(path);
    }
    throw unexpected("write", code);
  }

  @Override
  public CommandOutcome exec(String actor, String command, long timeoutSeconds) {
    byte[] body;
    try {
      body = json.writeValueAsBytes(java.util.Map.of("command", command, "timeoutSeconds", timeoutSeconds));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    HttpRequest.Builder builder = HttpRequest.newBuilder(router.resolve("/v1/exec"))
        .timeout(Duration.ofSeconds(timeoutSeconds).plus(EXEC_MARGIN))
        .header(TARGET_HEADER, atespace + "/" + actor)
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofByteArray(body));
    HttpResponse<byte[]> response = send(actor, builder);
    if (response.statusCode() != 200) {
      String code = sandboxdCode(response).orElseThrow(() -> unavailable("exec", response));
      throw unexpected("exec", code);
    }
    JsonNode result = parse(response).orElseThrow(() -> unavailable("exec", response));
    JsonNode exitCode = result.path("exitCode");
    return new CommandOutcome(
        exitCode.isNumber() ? exitCode.intValue() : null,
        result.path("output").asText(""),
        result.path("timedOut").asBoolean(false),
        result.path("truncated").asBoolean(false));
  }

  @Override
  public FileStat stat(String actor, String path) {
    HttpResponse<byte[]> response = send(actor, request(actor, "/v1/stat", path, FILE_TIMEOUT).GET());
    if (response.statusCode() == 200) {
      JsonNode result = parse(response).orElseThrow(() -> unavailable("stat", response));
      return result.path("type").asText().equals("file")
          ? new FileStat.RegularFile(result.path("size").asLong())
          : new FileStat.NotAFile();
    }
    String code = sandboxdCode(response).orElseThrow(() -> unavailable("stat", response));
    return switch (code) {
      case "FILE_NOT_FOUND" -> new FileStat.Missing();
      case "INVALID_PATH" -> new FileStat.Rejected();
      case "NOT_A_FILE" -> new FileStat.NotAFile();
      default -> throw unexpected("stat", code);
    };
  }

  @Override
  public ReadOutcome read(String actor, String path) {
    HttpResponse<byte[]> response = send(actor, request(actor, "/v1/files", path, FILE_TIMEOUT).GET());
    if (response.statusCode() == 200) {
      return new ReadOutcome.Content(response.body());
    }
    String code = sandboxdCode(response).orElseThrow(() -> unavailable("read", response));
    return switch (code) {
      case "FILE_NOT_FOUND" -> new ReadOutcome.Missing();
      case "NOT_A_FILE" -> new ReadOutcome.NotAFile();
      case "DOCUMENT_TOO_LARGE" -> new ReadOutcome.TooLarge();
      case "INVALID_PATH" -> new ReadOutcome.Rejected();
      default -> throw unexpected("read", code);
    };
  }

  private HttpRequest.Builder request(String actor, String endpoint, String path, Duration timeout) {
    URI uri = router.resolve(endpoint + "?path=" + URLEncoder.encode(path, StandardCharsets.UTF_8));
    return HttpRequest.newBuilder(uri).timeout(timeout).header(TARGET_HEADER, atespace + "/" + actor);
  }

  private HttpResponse<byte[]> send(String actor, HttpRequest.Builder builder) {
    try {
      return http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    } catch (IOException e) {
      throw new SubstrateUnavailableException("request to actor " + actor + " through the router failed", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new SubstrateUnavailableException("interrupted", e);
    }
  }

  private Optional<JsonNode> parse(HttpResponse<byte[]> response) {
    if (!response.headers().firstValue("Content-Type").orElse("").startsWith("application/json")) {
      return Optional.empty();
    }
    try {
      return Optional.of(json.readTree(response.body()));
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  private Optional<String> sandboxdCode(HttpResponse<byte[]> response) {
    return parse(response).map(node -> node.path("code").asText("")).filter(SANDBOXD_CODES::contains);
  }

  // Messages name the operation and status only: never a command, a path's content, or output.
  private static SubstrateUnavailableException unavailable(String operation, HttpResponse<byte[]> response) {
    return new SubstrateUnavailableException(
        "sandbox " + operation + " got HTTP " + response.statusCode() + " that is not a sandboxd answer");
  }

  private static IllegalStateException unexpected(String operation, String code) {
    return new IllegalStateException("sandboxd answered " + operation + " with " + code);
  }
}
