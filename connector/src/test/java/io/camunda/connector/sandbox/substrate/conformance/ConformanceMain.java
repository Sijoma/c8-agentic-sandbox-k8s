package io.camunda.connector.sandbox.substrate.conformance;

import io.camunda.connector.sandbox.substrate.adapter.GrpcActorApi;
import io.camunda.connector.sandbox.substrate.adapter.Posture;
import io.camunda.connector.sandbox.substrate.adapter.SubstrateSandboxService;
import io.camunda.connector.sandbox.substrate.adapter.SubstrateSettings;
import io.camunda.connector.sandbox.substrate.protocol.DocumentStore;
import io.camunda.connector.sandbox.substrate.protocol.SandboxCalls;
import io.camunda.connector.sandbox.substrate.protocol.ToolCall;
import io.camunda.connector.sandbox.substrate.protocol.ToolCall.Input;
import io.camunda.connector.sandbox.substrate.protocol.ToolCallResult;
import io.camunda.connector.sandbox.substrate.protocol.ToolCallResult.OutputEntry;
import io.grpc.ManagedChannel;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Drives the connector's protocol core against a live Substrate, from a pod in the cluster (SPEC.md M2). Prints one
 * PASS or FAIL line per check and exits 1 on any failure.
 *
 * <p>Configuration comes from environment variables; see {@code deploy/kind/conformance.yaml}.
 */
public final class ConformanceMain {

  private final SandboxCalls calls;
  private final SandboxCalls shortLived;
  /** Sandboxes whose posture allows one public host, to check that private services stay out of reach. */
  private final SandboxCalls publicEgress;
  private final Isolation.Target publicTarget =
      Isolation.parse("public=" + System.getenv().getOrDefault("ISOLATION_PUBLIC", "pypi.org:443:tls")).getFirst();
  private final MemoryDocuments documents = new MemoryDocuments();
  private final GrpcActorApi actors;
  private final String run = UUID.randomUUID().toString().substring(0, 8);
  private final List<String> handles = new ArrayList<>();
  private int failures;

  private ConformanceMain(SubstrateSettings settings, ManagedChannel channel, HttpClient router, Path tokenFile) {
    this.calls = new SandboxCalls(settings.sandboxService(channel, router), documents);
    SubstrateSettings fiveSeconds = new SubstrateSettings(settings.apiTarget(), settings.apiServerName(),
        settings.apiTokenFile(), settings.routerUri(), settings.serviceTrustBundle(),
        settings.routerClientCredentials(), settings.atespace(), settings.template(), Duration.ofSeconds(5));
    this.shortLived = new SandboxCalls(fiveSeconds.sandboxService(channel, router), documents);
    Posture egress = new Posture("conformance-public-egress", null, List.of(new Posture.Rule(
        List.of(publicTarget.host()), List.of(publicTarget.port()), null, null, null)));
    this.publicEgress = new SandboxCalls(settings.sandboxService(channel, router, egress), documents);
    this.actors = new GrpcActorApi(channel, GrpcActorApi.bearerTokenFile(tokenFile), settings.atespace());
  }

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
    ManagedChannel channel = settings.openApiChannel();
    try {
      ConformanceMain main = new ConformanceMain(settings, channel, settings.routerHttpClient(),
          settings.apiTokenFile());
      main.runAll();
      System.out.printf("%nSummary: %d failure(s)%n", main.failures);
      System.exit(main.failures == 0 ? 0 : 1);
    } finally {
      channel.shutdownNow();
    }
  }

  private void runAll() throws Exception {
    System.out.println("Conformance run " + run);
    check("exec creates a sandbox and runs python", this::execCreatesAndRuns);
    check("calls rejected by the checks create no actor", this::rejectedCallsCreateNothing);
    check("inputs and outputs, with per-output errors", this::inputsAndOutputs);
    check("five parallel creates with one request key give one handle", this::parallelCreates);
    check("timeout stops the command and still reads outputs", this::timeout);
    check("output over 30,000 characters keeps the tail", this::longOutput);
    check("symlinks out of the workspace are INVALID_PATH", this::symlinkEscape);
    check("files survive a synchronous suspend and a resume through the router", this::suspendAndResume);
    check("terminate ends the sandbox: SANDBOX_GONE by handle and by request key", this::terminate);
    check("lifetime expiry: SANDBOX_GONE by handle and by request key", this::expiry);
    check("posture none: no reply from the Kubernetes API or the internet", this::noEgress);
    check("isolation, posture none: no private service answers a sandbox, by name or by address", this::isolationNone);
    check("isolation, public egress: the allowed host answers, private services still do not",
        this::isolationPublicEgress);
  }

  // --- checks -------------------------------------------------------------------------------------------------

  private void execCreatesAndRuns() {
    ToolCallResult result = calls.handle(ToolCall.exec(key("run"), null, "python3 -c 'print(6 * 7)'"));
    expect(result.status(), "ok", "status");
    expect(result.result().output(), "42\n", "output");
    expect(result.result().exitCode(), 0, "exitCode");
    expect(result.result().timeout(), "PT1M", "timeout");
    String handle = track(result);
    expectTrue(handle.matches("c8-poc/sbx-[0-9a-f]{32}/.+"), "handle format: " + handle);
  }

  private void rejectedCallsCreateNothing() {
    String key = key("rejected");
    ToolCallResult empty = calls.handle(new ToolCall("exec", key, null, " ", null, List.of(), List.of()));
    ToolCallResult badTimeout = calls.handle(new ToolCall("exec", key, null, "ls", "PT0S", null, null));
    expect(empty.error().code(), "INVALID_REQUEST", "empty call");
    expect(badTimeout.error().code(), "INVALID_REQUEST", "bad timeout");
    expectTrue(actors.get(SubstrateSandboxService.actorName(key)).isEmpty(), "no actor exists for the key");
  }

  private void inputsAndOutputs() {
    String script = documents.add("""
        import os
        os.makedirs("out", exist_ok=True)
        rows = open("data/in.csv").read().split()
        open("out/report.txt", "w").write(str(sum(int(r) for r in rows)))
        """);
    String data = documents.add("1\n2\n39\n");
    ToolCallResult result = calls.handle(new ToolCall("exec", key("io"), null,
        "python3 sum.py && mkdir -p folder && head -c 8388609 /dev/zero > big.bin", "PT2M",
        List.of(new Input("sum.py", script), new Input("data/in.csv", data)),
        List.of("out/report.txt", "missing.txt", "folder", "big.bin", "/etc/passwd")));
    track(result);
    expect(result.status(), "ok", "status");
    List<OutputEntry> outputs = result.result().outputs();
    expect(documents.text(outputs.get(0).document()), "42", "report content");
    expect(outputs.get(1).error().code(), "FILE_NOT_FOUND", "missing.txt");
    expect(outputs.get(1).error().message(), "File missing.txt not found", "missing.txt message");
    expect(outputs.get(2).error().code(), "NOT_A_FILE", "folder");
    expect(outputs.get(3).error().code(), "DOCUMENT_TOO_LARGE", "big.bin");
    expect(outputs.get(4).error().code(), "INVALID_PATH", "/etc/passwd");
  }

  private void parallelCreates() throws Exception {
    String key = key("parallel");
    ExecutorService pool = Executors.newFixedThreadPool(5);
    try {
      List<Future<ToolCallResult>> futures = new ArrayList<>();
      for (int i = 0; i < 5; i++) {
        futures.add(pool.submit(() -> calls.handle(ToolCall.exec(key, null, "true"))));
      }
      Set<String> distinct = new HashSet<>();
      for (Future<ToolCallResult> future : futures) {
        ToolCallResult result = future.get();
        expect(result.status(), "ok", "status");
        distinct.add(result.handle());
      }
      expect(distinct.size(), 1, "distinct handles");
      handles.addAll(distinct);
    } finally {
      pool.shutdownNow();
    }
  }

  private void timeout() {
    long started = System.nanoTime();
    ToolCallResult result = calls.handle(new ToolCall("exec", key("timeout"), null,
        "echo partial > partial.txt; echo noise; sleep 30", "PT2S", null, List.of("partial.txt")));
    track(result);
    long seconds = Duration.ofNanos(System.nanoTime() - started).toSeconds();
    expectTrue(result.result().timedOut(), "timedOut");
    expect(result.result().exitCode(), null, "exitCode");
    expect(result.result().output(), "", "output");
    expect(result.result().timeout(), "PT2S", "timeout");
    expect(documents.text(result.result().outputs().getFirst().document()), "partial\n", "partial output");
    expectTrue(seconds < 20, "returned in " + seconds + " s, not after the 30 s command");
  }

  private void longOutput() {
    ToolCallResult result = calls.handle(ToolCall.exec(key("long"), null,
        "python3 -c \"print('start' + 'x' * 40000, end='')\""));
    track(result);
    expectTrue(result.result().truncated(), "truncated");
    expect(result.result().output(), "x".repeat(30_000), "the last 30,000 characters");
  }

  private void symlinkEscape() {
    ToolCallResult setUp = calls.handle(ToolCall.exec(key("symlink"), null, "ln -s /etc etc-link"));
    String handle = track(setUp);
    ToolCallResult read = calls.handle(new ToolCall("exec", key("symlink"), handle, null, null, null,
        List.of("etc-link/passwd")));
    expect(read.result().outputs().getFirst().error().code(), "INVALID_PATH", "output through the link");
    ToolCallResult write = calls.handle(new ToolCall("exec", key("symlink"), handle, "true", null,
        List.of(new Input("etc-link/evil", documents.add("x"))), null));
    expect(write.error().code(), "INVALID_PATH", "input through the link");
  }

  private void suspendAndResume() {
    ToolCallResult written = calls.handle(ToolCall.exec(key("suspend"), null, "echo kept > kept.txt"));
    String handle = track(written);
    actors.suspend(handle.split("/")[1]);
    ToolCallResult read = calls.handle(ToolCall.exec(key("suspend"), handle, "cat kept.txt"));
    expect(read.result().output(), "kept\n", "file after resume");
  }

  private void terminate() {
    String key = key("terminate");
    String handle = track(calls.handle(ToolCall.exec(key, null, "true")));
    expect(calls.handle(ToolCall.terminate(handle)), ToolCallResult.terminated(handle), "terminate");
    expect(calls.handle(ToolCall.exec(key, handle, "true")).error().code(), "SANDBOX_GONE", "by handle");
    ToolCallResult byKey = calls.handle(ToolCall.exec(key, null, "true"));
    expect(byKey.error().code(), "SANDBOX_GONE", "by request key");
    expect(byKey.handle(), handle, "handle of the ended sandbox");
    expect(calls.handle(ToolCall.terminate(handle)), ToolCallResult.terminated(handle), "terminate again");
    expect(calls.handle(ToolCall.terminate(null)), ToolCallResult.terminated(null), "terminate without a handle");
  }

  private void expiry() throws InterruptedException {
    String key = key("expiry");
    String handle = track(shortLived.handle(ToolCall.exec(key, null, "true")));
    Thread.sleep(6_000);
    expect(shortLived.handle(ToolCall.exec(key, handle, "true")).error().code(), "SANDBOX_GONE", "by handle");
    expect(shortLived.handle(ToolCall.exec(key, null, "true")).error().code(), "SANDBOX_GONE", "by request key");
  }

  private void noEgress() {
    String probe = """
        import socket, ssl, sys
        try:
            s = socket.create_connection((sys.argv[1], int(sys.argv[2])), timeout=4)
            c = ssl.create_default_context(); c.check_hostname = False; c.verify_mode = ssl.CERT_NONE
            s = c.wrap_socket(s, server_hostname="probe"); s.settimeout(4)
            s.sendall(b"GET / HTTP/1.1\\r\\nHost: probe\\r\\n\\r\\n")
            print("reachable" if s.recv(64) else "blocked")
        except Exception:
            print("blocked")
        """;
    String key = key("egress");
    ToolCallResult result = calls.handle(new ToolCall("exec", key, null,
        "python3 probe.py kubernetes.default.svc 443; python3 probe.py 10.96.0.1 443; python3 probe.py 1.1.1.1 443",
        "PT1M", List.of(new Input("probe.py", documents.add(probe))), null));
    track(result);
    expect(result.result().output(), "blocked\nblocked\nblocked\n", "probe results");
  }

  // --- helpers ------------------------------------------------------------------------------------------------

  private String key(String name) {
    return "conformance-" + run + "-" + name;
  }

  private String track(ToolCallResult result) {
    if (result.handle() != null && !handles.contains(result.handle())) {
      handles.add(result.handle());
    }
    return result.handle();
  }

  private interface Check {
    void run() throws Exception;
  }

  private final List<String> problems = new ArrayList<>();

  private void isolationNone() {
    List<Isolation.Target> targets = Isolation.parse(System.getenv("ISOLATION_TARGETS"));
    Map<String, String> seen = probeInSandbox(calls, key("isolation-none"), targets);
    report(targets, seen);
  }

  private void isolationPublicEgress() {
    List<Isolation.Target> targets = new ArrayList<>(Isolation.parse(System.getenv("ISOLATION_TARGETS")));
    Map<String, String> seen = probeInSandbox(publicEgress, key("isolation-public"),
        java.util.stream.Stream.concat(targets.stream(), java.util.stream.Stream.of(publicTarget)).toList());
    expect(seen.get(publicTarget.label()), "REPLY", publicTarget.host() + " (allowed) from the sandbox");
    seen.remove(publicTarget.label());
    seen.remove(publicTarget.label() + "@ip");
    report(targets, seen);
  }

  /** Runs the probe in a sandbox of {@code via}; label to what the sandbox saw. */
  private Map<String, String> probeInSandbox(SandboxCalls via, String key, List<Isolation.Target> targets) {
    ToolCallResult result = via.handle(new ToolCall("exec", key, null, "python3 probe.py", "PT4M", List.of(
        new Input("probe.py", documents.add(Isolation.SANDBOX_PROBE)),
        new Input("targets.txt", documents.add(Isolation.sandboxTargets(targets)))), null));
    track(result);
    expect(result.status(), "ok", "probe status");
    Map<String, String> seen = new java.util.LinkedHashMap<>();
    if (result.result() != null) {
      for (String line : result.result().output().split("\n")) {
        String[] parts = line.trim().split(" ");
        if (parts.length == 2) {
          seen.put(parts[0], parts[1]);
        }
      }
    }
    return seen;
  }

  /**
   * Fails on any private service that answered the sandbox, and prints what the runner and the sandbox saw. A target
   * the runner cannot reach either proves nothing; at least one target must answer the runner.
   */
  private void report(List<Isolation.Target> targets, Map<String, String> seen) {
    int controlled = 0;
    for (Isolation.Target t : targets) {
      Isolation.Seen control = Isolation.control(t);
      if (control == Isolation.Seen.REPLY) {
        controlled++;
      }
      String byName = seen.getOrDefault(t.label(), "MISSING");
      String byAddress = seen.get(t.label() + "@ip");
      System.out.printf("        %-22s runner %-8s sandbox %-8s%s%s%n", t.label(), control, byName,
          byAddress == null ? "" : " by address " + byAddress,
          control == Isolation.Seen.REPLY ? "" : "   (not reachable from the runner either: proves nothing)");
      expectTrue(!"MISSING".equals(byName), t.label() + " was not probed in the sandbox");
      expectTrue(!"REPLY".equals(byName), t.label() + " answered the sandbox by name");
      expectTrue(!"REPLY".equals(byAddress), t.label() + " answered the sandbox by address");
    }
    expectTrue(controlled > 0, "no target answered the runner, so the check proves nothing");
  }

  private void check(String name, Check check) {
    problems.clear();
    int firstHandle = handles.size();
    try {
      check.run();
    } catch (Exception | AssertionError e) {
      StringBuilder chain = new StringBuilder("threw " + e);
      for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
        chain.append("\n          caused by ").append(cause);
      }
      problems.add(chain.toString());
    }
    // Nothing suspends idle actors yet (the controller is not built), so free each check's workers when it ends.
    for (String handle : handles.subList(firstHandle, handles.size())) {
      try {
        calls.handle(ToolCall.terminate(handle));
      } catch (RuntimeException e) {
        problems.add("terminate " + handle + " threw " + e);
      }
    }
    if (problems.isEmpty()) {
      System.out.println("PASS  " + name);
    } else {
      failures++;
      System.out.println("FAIL  " + name);
      problems.forEach(p -> System.out.println("        " + p));
    }
  }

  private void expect(Object actual, Object expected, String what) {
    if (!Objects.equals(actual, expected)) {
      String shown = String.valueOf(actual);
      problems.add(what + ": got " + (shown.length() > 120 ? shown.substring(0, 120) + "..." : shown)
          + ", want " + expected);
    }
  }

  private void expectTrue(boolean condition, String what) {
    if (!condition) {
      problems.add(what);
    }
  }

  private static String env(String name) {
    String value = System.getenv(name);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("environment variable " + name + " is not set");
    }
    return value;
  }

  /** Documents in memory; references are strings. */
  private static final class MemoryDocuments implements DocumentStore {
    private final Map<String, byte[]> content = new ConcurrentHashMap<>();
    private final AtomicInteger next = new AtomicInteger();

    String add(String text) {
      String reference = "doc-" + next.incrementAndGet();
      content.put(reference, text.getBytes(StandardCharsets.UTF_8));
      return reference;
    }

    String text(Object reference) {
      byte[] bytes = content.get((String) reference);
      return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    @Override
    public byte[] readAtMost(Object reference, int limit) {
      byte[] bytes = content.get((String) reference);
      return Arrays.copyOf(bytes, Math.min(limit, bytes.length));
    }

    @Override
    public Object create(String path, byte[] bytes) {
      String reference = "doc-" + next.incrementAndGet();
      content.put(reference, bytes);
      return reference;
    }
  }
}
