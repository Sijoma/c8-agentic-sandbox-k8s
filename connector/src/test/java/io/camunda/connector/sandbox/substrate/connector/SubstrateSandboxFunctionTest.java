package io.camunda.connector.sandbox.substrate.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.connector.api.document.Document;
import io.camunda.connector.api.document.DocumentCreationRequest;
import io.camunda.connector.api.document.DocumentLinkParameters;
import io.camunda.connector.api.document.DocumentMetadata;
import io.camunda.connector.api.document.DocumentReference;
import io.camunda.connector.api.error.ConnectorRetryException;
import io.camunda.connector.api.outbound.JobContext;
import io.camunda.connector.api.outbound.OutboundConnectorContext;
import io.camunda.connector.sandbox.substrate.adapter.SubstrateUnavailableException;
import io.camunda.connector.sandbox.substrate.connector.SandboxRequest.Data;
import io.camunda.connector.sandbox.substrate.connector.SandboxRequest.InputFile;
import io.camunda.connector.sandbox.substrate.connector.SandboxRequest.ToolCallInput;
import io.camunda.connector.sandbox.substrate.protocol.FakeSandboxService;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.CommandOutcome;
import io.grpc.Status;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import io.camunda.connector.sandbox.substrate.adapter.SandboxLimits;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The connector as the runtime calls it: bound variables in, the protocol result shape out. */
class SubstrateSandboxFunctionTest {

  private final FakeSandboxService sandboxes = new FakeSandboxService();
  private final SubstrateSandboxFunction function = new SubstrateSandboxFunction(() -> sandboxes);
  private final List<DocumentCreationRequest> created = new ArrayList<>();

  private Object run(ToolCallInput toolCall) {
    return function.execute(new FakeContext(new SandboxRequest(new Data(toolCall, null))));
  }

  private static ToolCallInput exec(String handle, String command, List<InputFile> inputs, List<String> outputs) {
    return new ToolCallInput("exec", "key-1", handle, command, null, inputs, outputs);
  }

  @Test
  @SuppressWarnings("unchecked")
  void execReturnsTheProtocolShapeWithDocumentsForOutputs() {
    sandboxes.commands = (command, timeout) -> {
      sandboxes.sandbox("handle-1").files.put("out/report.csv", "a,b".getBytes(StandardCharsets.UTF_8));
      return new CommandOutcome(0, "done\n", false, false);
    };

    var result = (Map<String, Object>) run(exec(null, "python3 a.py",
        List.of(new InputFile("a.py", new FakeDocument("print(1)"))), List.of("out/report.csv", "missing.txt")));

    assertThat(result).containsOnlyKeys("status", "handle", "result");
    assertThat(result).containsEntry("status", "ok").containsEntry("handle", "handle-1");
    var exec = (Map<String, Object>) result.get("result");
    assertThat(exec).containsExactly(
        Map.entry("exitCode", 0), Map.entry("output", "done\n"), Map.entry("timedOut", false),
        Map.entry("truncated", false), Map.entry("timeout", "PT1M"), Map.entry("outputs", exec.get("outputs")));
    var outputs = (List<Map<String, Object>>) exec.get("outputs");
    assertThat(outputs.get(0)).containsOnlyKeys("path", "document").containsEntry("path", "out/report.csv");
    assertThat(outputs.get(0).get("document")).isInstanceOf(FakeDocument.class);
    assertThat(outputs.get(1)).containsOnlyKeys("path", "error");
    assertThat(outputs.get(1).get("error"))
        .isEqualTo(Map.of("code", "FILE_NOT_FOUND", "message", "File missing.txt not found"));
    assertThat(sandboxes.sandbox("handle-1").files.get("a.py")).asString(StandardCharsets.UTF_8).isEqualTo("print(1)");
  }

  @Test
  void outputDocumentsGetTheFileNameAContentTypeAndTheProcessInstance() {
    sandboxes.commands = (command, timeout) -> {
      sandboxes.sandbox("handle-1").files.put("charts/plot.png", new byte[] {1, 2});
      sandboxes.sandbox("handle-1").files.put("data.weird", new byte[] {3});
      return new CommandOutcome(0, "", false, false);
    };

    run(exec(null, "plot", null, List.of("charts/plot.png", "data.weird")));

    assertThat(created).hasSize(2);
    assertThat(created.get(0).fileName()).isEqualTo("plot.png");
    assertThat(created.get(0).contentType()).isEqualTo("image/png");
    assertThat(created.get(0).processInstanceKey()).isEqualTo(4711L);
    assertThat(created.get(1).contentType()).isEqualTo("application/octet-stream");
  }

  @Test
  @SuppressWarnings("unchecked")
  void errorAndTerminateResultsKeepANullHandleAndHaveNoResult() {
    var error = (Map<String, Object>) run(exec(null, " ", null, null));
    var terminated = (Map<String, Object>) run(new ToolCallInput("terminate", null, null, null, null, null, null));

    assertThat(error).containsOnlyKeys("status", "handle", "error").containsEntry("handle", null);
    assertThat(((Map<String, Object>) error.get("error")).get("code")).isEqualTo("INVALID_REQUEST");
    assertThat(terminated).containsOnlyKeys("status", "handle").containsEntry("status", "ok")
        .containsEntry("handle", null);
  }

  @Test
  @SuppressWarnings("unchecked")
  void exitCodeIsPresentAndNullAfterATimeout() {
    sandboxes.commands = (command, timeout) -> new CommandOutcome(null, "", true, false);

    var exec = (Map<String, Object>) ((Map<String, Object>) run(exec(null, "sleep 999", null, null))).get("result");

    assertThat(exec).containsEntry("exitCode", null).containsEntry("timedOut", true);
  }

  @Test
  void transientSubstrateFailuresAreRetriedWithABackoff() {
    SubstrateSandboxFunction unavailable = new SubstrateSandboxFunction(() -> {
      throw new SubstrateUnavailableException("sandbox exec got HTTP 503");
    });
    SubstrateSandboxFunction grpcUnavailable = new SubstrateSandboxFunction(() -> {
      throw Status.UNAVAILABLE.asRuntimeException();
    });
    var context = new FakeContext(new SandboxRequest(new Data(exec(null, "ls", null, null), null)));

    for (var f : List.of(unavailable, grpcUnavailable)) {
      assertThatThrownBy(() -> f.execute(context))
          .isInstanceOfSatisfying(ConnectorRetryException.class, e -> {
            assertThat(e.getBackoffDuration()).isEqualTo(Duration.ofSeconds(10));
            assertThat(e.getErrorCode()).isEqualTo("SUBSTRATE_UNAVAILABLE");
          });
    }
  }

  @Test
  void aReachedLimitWaitsWithALongerBackoff() {
    SubstrateSandboxFunction limited = new SubstrateSandboxFunction(() -> {
      throw new SandboxLimits.LimitReachedException("this Camunda cluster runs 10 sandboxes, its limit is 10");
    });

    assertThatThrownBy(() -> limited.execute(new FakeContext(new SandboxRequest(new Data(exec(null, "ls", null, null), null)))))
        .isInstanceOfSatisfying(ConnectorRetryException.class, e -> {
          assertThat(e.getErrorCode()).isEqualTo("SANDBOX_LIMIT");
          assertThat(e.getBackoffDuration()).isEqualTo(Duration.ofSeconds(60));
          assertThat(e.getMessage()).contains("its limit is 10");
        });
  }

  @Test
  void otherFailuresAreNotRetriedAsTransient() {
    SubstrateSandboxFunction denied = new SubstrateSandboxFunction(() -> {
      throw Status.PERMISSION_DENIED.asRuntimeException();
    });

    assertThatThrownBy(() -> denied.execute(new FakeContext(new SandboxRequest(new Data(exec(null, "ls", null, null), null)))))
        .isNotInstanceOf(ConnectorRetryException.class);
  }

  @Test
  void theElementsPostureChoosesTheSandboxes() {
    List<String> asked = new ArrayList<>();
    SubstrateSandboxFunction byPosture = new SubstrateSandboxFunction(posture -> {
      asked.add(posture);
      return sandboxes;
    }, null);
    sandboxes.commands = (command, timeout) -> new CommandOutcome(0, "", false, false);

    byPosture.execute(new FakeContext(new SandboxRequest(new Data(exec(null, "ls", null, null), "openrouter"))));
    byPosture.execute(new FakeContext(new SandboxRequest(new Data(exec(null, "ls", null, null), " "))));

    assertThat(asked).containsExactly("openrouter", "none");
  }

  @Test
  void anUnknownPostureFailsTheJobWithoutARetry() {
    assertThatThrownBy(() -> function.execute(
        new FakeContext(new SandboxRequest(new Data(exec(null, "ls", null, null), "github")))))
        .isInstanceOf(IllegalArgumentException.class)
        .isNotInstanceOf(ConnectorRetryException.class)
        .hasMessage("unknown posture github; this connector runtime defines none");
  }

  @Test
  void aJobWithoutAToolCallIsNotAProtocolCall() {
    assertThatThrownBy(() -> function.execute(new FakeContext(new SandboxRequest(null))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void twoProcessInstancesNeverShareASandboxWhateverTheirKeys() {
    var call = new SandboxRequest(new Data(exec(null, "ls", null, null), null));

    String first = handleOf(function.execute(new FakeContext(call, 4711)));
    String again = handleOf(function.execute(new FakeContext(call, 4711)));
    String other = handleOf(function.execute(new FakeContext(call, 4712)));

    assertThat(again).as("the same instance and key").isEqualTo(first);
    assertThat(other).as("another instance, the same key").isNotEqualTo(first);
    assertThat(sandboxes.events).filteredOn(e -> e.startsWith("create"))
        .containsExactly("create 4711/key-1", "create 4711/key-1", "create 4712/key-1");
  }

  @Test
  void withASecretTheSandboxKeyIsAnHmacOfTheInstanceAndKey() {
    byte[] secret = "a-slot-secret-of-at-least-32-characters".getBytes(StandardCharsets.UTF_8);
    var withSecret = new SubstrateSandboxFunction(posture -> sandboxes, secret);
    var call = new SandboxRequest(new Data(exec(null, "ls", null, null), null));

    withSecret.execute(new FakeContext(call, 4711));

    // printf '4711/key-1' | openssl dgst -sha256 -hmac 'a-slot-secret-of-at-least-32-characters'
    assertThat(sandboxes.events).contains("create 7434bd0edba6733a059784eb2ebfb6fafe848684863575e280517baffb5324d1");
  }

  @Test
  void endingWithoutAHandleEndsTheSandboxOfThisInstanceOnly() {
    function.execute(new FakeContext(new SandboxRequest(new Data(exec(null, "ls", null, null), null)), 4711));
    var end = new ToolCallInput("terminate", "key-1", null, null, null, null, null);

    function.execute(new FakeContext(new SandboxRequest(new Data(end, null)), 4712));
    function.execute(new FakeContext(new SandboxRequest(new Data(end, null)), 4711));

    assertThat(sandboxes.events).filteredOn(e -> e.startsWith("end")).containsExactly("end 4712/key-1", "end 4711/key-1");
    assertThat(sandboxes.gone).containsExactly("handle-1");
  }

  @SuppressWarnings("unchecked")
  private static String handleOf(Object result) {
    return (String) ((Map<String, Object>) result).get("handle");
  }

  private final class FakeContext implements OutboundConnectorContext {
    private final SandboxRequest request;
    private final long processInstanceKey;

    FakeContext(SandboxRequest request) {
      this(request, 4711);
    }

    FakeContext(SandboxRequest request, long processInstanceKey) {
      this.request = request;
      this.processInstanceKey = processInstanceKey;
    }

    @Override
    public JobContext getJobContext() {
      return new JobContext() {
        public long getJobKey() { return 1; }
        public Map<String, String> getCustomHeaders() { return Map.of(); }
        public String getVariables() { return "{}"; }
        public String getType() { return SubstrateSandboxFunction.TYPE; }
        public long getProcessInstanceKey() { return processInstanceKey; }
        public String getBpmnProcessId() { return "process"; }
        public int getProcessDefinitionVersion() { return 1; }
        public long getProcessDefinitionKey() { return 2; }
        public String getElementId() { return "sandbox"; }
        public long getElementInstanceKey() { return 3; }
        public String getTenantId() { return "<default>"; }
      };
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T bindVariables(Class<T> cls) {
      return (T) request;
    }

    @Override
    public Document resolve(DocumentReference reference) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Document create(DocumentCreationRequest request) {
      created.add(request);
      try (InputStream in = request.content()) {
        return new FakeDocument(new String(in.readAllBytes(), StandardCharsets.UTF_8));
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  private record FakeDocument(String text) implements Document {
    @Override
    public DocumentMetadata metadata() {
      return null;
    }

    @Override
    public String asBase64() {
      return null;
    }

    @Override
    public InputStream asInputStream() {
      return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public byte[] asByteArray() {
      return text.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public DocumentReference reference() {
      return null;
    }

    @Override
    public String generateLink(DocumentLinkParameters parameters) {
      return null;
    }
  }
}
