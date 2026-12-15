package io.camunda.connector.sandbox.substrate.conformance;

import io.camunda.connector.sandbox.substrate.adapter.GrpcActorApi;
import io.camunda.connector.sandbox.substrate.adapter.SubstrateSettings;
import io.camunda.connector.sandbox.substrate.protocol.DocumentStore;
import io.camunda.connector.sandbox.substrate.protocol.SandboxCalls;
import io.camunda.connector.sandbox.substrate.protocol.ToolCall;
import io.camunda.connector.sandbox.substrate.protocol.ToolCallResult;
import io.grpc.ManagedChannel;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Connector-side latencies toward M4 (SPEC.md section 10), from a pod in the cluster with the connector's credentials:
 * for N sandboxes, one at a time, the first call (create and first exec), a warm exec, a synchronous suspend through
 * the API, and an exec that resumes the sandbox through the router. Prints one CSV line per sandbox, then p50, p95 and
 * max per step. Each exec runs {@code true}. Configured like {@link ConformanceMain}, plus {@code LATENCY_COUNT}.
 */
public final class LatencyMain {

  private static final DocumentStore NO_DOCUMENTS = new DocumentStore() {
    @Override
    public byte[] readAtMost(Object reference, int limit) {
      throw new UnsupportedOperationException("no documents in latency runs");
    }

    @Override
    public Object create(String path, byte[] bytes) {
      throw new UnsupportedOperationException("no documents in latency runs");
    }
  };

  public static void main(String[] args) throws Exception {
    SubstrateSettings settings = new SubstrateSettings(
        env("SUBSTRATE_API_TARGET"),
        env("SUBSTRATE_API_SERVER_NAME"),
        Path.of(env("SUBSTRATE_API_TOKEN_FILE")),
        URI.create(env("SUBSTRATE_ROUTER_URI")),
        Path.of(env("SUBSTRATE_SERVICE_TRUST_BUNDLE")),
        Path.of(env("SUBSTRATE_ROUTER_CLIENT_CREDENTIALS")),
        env("SUBSTRATE_ATESPACE"),
        env("SUBSTRATE_TEMPLATE"),
        Duration.parse(env("SUBSTRATE_LIFETIME")));
    int count = Integer.parseInt(System.getenv().getOrDefault("LATENCY_COUNT", "100"));
    String run = UUID.randomUUID().toString().substring(0, 8);
    ManagedChannel channel = settings.openApiChannel();
    try {
      SandboxCalls calls = new SandboxCalls(settings.sandboxService(channel, settings.routerHttpClient()), NO_DOCUMENTS);
      GrpcActorApi actors = new GrpcActorApi(channel, GrpcActorApi.bearerTokenFile(settings.apiTokenFile()),
          settings.atespace());
      String[] steps = {"first_call", "warm_exec", "sync_suspend", "resume_exec"};
      List<long[]> rows = new ArrayList<>();
      System.out.printf("Latency run %s, %d sandboxes%ncsv,i,%s%n", run, count, String.join(",", steps));
      for (int i = 1; i <= count; i++) {
        String key = "latency-" + run + "-" + i;
        long[] row = new long[steps.length];
        long t = System.nanoTime();
        String handle = ok(calls.handle(ToolCall.exec(key, null, "true"))).handle();
        row[0] = since(t);
        t = System.nanoTime();
        ok(calls.handle(ToolCall.exec(key, handle, "true")));
        row[1] = since(t);
        t = System.nanoTime();
        actors.suspend(handle.split("/")[1]);
        row[2] = since(t);
        t = System.nanoTime();
        ok(calls.handle(ToolCall.exec(key, handle, "true")));
        row[3] = since(t);
        calls.handle(ToolCall.terminate(handle));
        rows.add(row);
        System.out.printf("csv,%d,%d,%d,%d,%d%n", i, row[0], row[1], row[2], row[3]);
      }
      System.out.printf("%n%-14s %8s %8s %8s%n", "step", "p50_ms", "p95_ms", "max_ms");
      for (int s = 0; s < steps.length; s++) {
        int column = s;
        long[] values = rows.stream().mapToLong(r -> r[column]).sorted().toArray();
        System.out.printf("%-14s %8d %8d %8d%n", steps[s], rank(values, 50), rank(values, 95), rank(values, 100));
      }
    } finally {
      channel.shutdownNow();
    }
  }

  private static ToolCallResult ok(ToolCallResult result) {
    if (result.error() != null || result.result() == null || !Integer.valueOf(0).equals(result.result().exitCode())) {
      throw new IllegalStateException("exec failed: " + result.status() + " " + result.error());
    }
    return result;
  }

  private static long since(long start) {
    return (System.nanoTime() - start) / 1_000_000;
  }

  /** Nearest-rank percentile of sorted values. */
  private static long rank(long[] sorted, int percentile) {
    int index = (int) Math.ceil(percentile / 100.0 * sorted.length) - 1;
    return sorted[Math.max(0, Math.min(index, sorted.length - 1))];
  }

  private static String env(String name) {
    String value = System.getenv(name);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException(name + " is not set");
    }
    return value;
  }
}
