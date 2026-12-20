package io.camunda.connector.sandbox.substrate.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.connector.sandbox.substrate.protocol.SandboxService.CommandOutcome;
import io.camunda.connector.sandbox.substrate.protocol.ToolCall.Input;
import io.camunda.connector.sandbox.substrate.protocol.ToolCallResult.Failure;
import io.camunda.connector.sandbox.substrate.protocol.ToolCallResult.OutputEntry;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The connector side of the sandbox protocol. Expected texts are copied from the protocol page. */
class SandboxCallsTest {

  private static final int MIB_8 = 8 * 1024 * 1024;

  private final FakeSandboxService sandboxes = new FakeSandboxService();
  private final FakeDocumentStore documents = new FakeDocumentStore();
  private final SandboxCalls calls = new SandboxCalls(sandboxes, documents);

  private static ToolCall exec(String handle, String command, String timeout, List<Input> inputs, List<String> outputs) {
    return new ToolCall("exec", "key-1", handle, command, timeout, inputs, outputs);
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private String text(OutputEntry entry) {
    return new String(documents.content(entry.document()), StandardCharsets.UTF_8);
  }

  @Nested
  class Operations {

    @Test
    void unknownOperationIsUnsupported() {
      ToolCallResult result = calls.handle(new ToolCall("upload", "key-1", null, "ls", null, null, null));

      assertThat(result).isEqualTo(
          ToolCallResult.error(null, "UNSUPPORTED_OPERATION", "Unsupported operation: upload"));
      assertThat(sandboxes.events).isEmpty();
    }

    @Test
    void terminateWithoutAHandleOrASandboxIsOk() {
      assertThat(calls.handle(ToolCall.terminate(null))).isEqualTo(new ToolCallResult("ok", null, null, null));
      assertThat(sandboxes.events).containsExactly("end ");
    }

    @Test
    void terminateWithoutAHandleEndsTheSandboxOfTheRequestKey() {
      String handle = calls.handle(ToolCall.exec("key-1", null, "true")).handle();

      assertThat(calls.handle(new ToolCall("terminate", "key-1", null, null, null, null, null)))
          .isEqualTo(new ToolCallResult("ok", handle, null, null));
      assertThat(calls.handle(ToolCall.exec("key-1", null, "true")))
          .isEqualTo(ToolCallResult.error(handle, "SANDBOX_GONE", "The sandbox has ended."));
    }

    @Test
    void terminateEndsTheSandboxAndLaterCallsGetSandboxGone() {
      String handle = calls.handle(ToolCall.exec("key-1", null, "true")).handle();

      assertThat(calls.handle(ToolCall.terminate(handle))).isEqualTo(new ToolCallResult("ok", handle, null, null));
      assertThat(calls.handle(ToolCall.exec("key-1", handle, "true")))
          .isEqualTo(ToolCallResult.error(handle, "SANDBOX_GONE", "The sandbox has ended."));
      assertThat(calls.handle(ToolCall.exec("key-1", null, "true")))
          .as("a create under the used request key")
          .isEqualTo(ToolCallResult.error(handle, "SANDBOX_GONE", "The sandbox has ended."));
    }

    @Test
    void terminateOfAGoneSandboxIsOk() {
      sandboxes.gone.add("handle-9");

      assertThat(calls.handle(ToolCall.terminate("handle-9"))).isEqualTo(new ToolCallResult("ok", "handle-9", null, null));
    }

    @Test
    void execWithoutARequestKeyUsesTheDefaultSandbox() {
      String blank = calls.handle(new ToolCall("exec", " ", null, "ls", null, null, null)).handle();
      String absent = calls.handle(new ToolCall("exec", null, null, "ls", null, null, null)).handle();

      assertThat(blank).isEqualTo(absent);
      assertThat(sandboxes.events).filteredOn(e -> e.startsWith("create")).containsExactly("create ", "create ");
    }
  }

  @Nested
  class RejectedBeforeAnySandboxWork {

    @Test
    void emptyCall() {
      ToolCallResult result = calls.handle(exec(null, "  ", " ", List.of(), List.of()));

      assertThat(result.error()).isEqualTo(new Failure("INVALID_REQUEST",
          "This call has nothing to do. Send a command. Or send outputs to get files that are already in the sandbox."));
      assertThat(result.handle()).isNull();
      assertThat(sandboxes.events).isEmpty();
    }

    @Test
    void inputsWithoutACommand() {
      String doc = documents.add(bytes("x"));

      ToolCallResult result = calls.handle(exec("handle-1", null, null, List.of(new Input("a.py", doc)), List.of("b")));

      assertThat(result).isEqualTo(ToolCallResult.error("handle-1", "INVALID_REQUEST",
          "Inputs need a command. Send the inputs in the same call as the command that uses them. Add outputs to the"
              + " same call to get the result files."));
      assertThat(sandboxes.events).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"90 seconds", "PT0S", "-PT5S", "P1M", "PT"})
    void badTimeout(String timeout) {
      ToolCallResult result = calls.handle(exec(null, "ls", timeout, null, null));

      assertThat(result.error()).isEqualTo(new Failure("INVALID_REQUEST",
          "The timeout must be a positive ISO 8601 duration, for example PT90S. The maximum is PT4M. A larger value is"
              + " changed to PT4M."));
      assertThat(sandboxes.events).isEmpty();
    }

    @Test
    void inputWithoutAPathOrADocument() {
      String doc = documents.add(bytes("x"));
      String message =
          "Each input needs a path and a document handle. To create a file from text, write the file in the command.";

      assertThat(calls.handle(exec(null, "ls", null, List.of(new Input(null, doc)), null)).error())
          .isEqualTo(new Failure("INVALID_REQUEST", message));
      assertThat(calls.handle(exec(null, "ls", null, List.of(new Input("a.py", null)), null)).error())
          .isEqualTo(new Failure("INVALID_REQUEST", message));
      assertThat(sandboxes.events).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/etc/passwd", "..", "../a", "a/../b", "a/.."})
    void invalidInputPath(String path) {
      String doc = documents.add(bytes("x"));

      ToolCallResult result = calls.handle(exec("handle-1", "ls", null, List.of(new Input(path, doc)), null));

      assertThat(result).isEqualTo(ToolCallResult.error("handle-1", "INVALID_PATH",
          "A path must be relative to the working directory of the command. Do not use an absolute path. Do not use"
              + " '..' in a path."));
      assertThat(sandboxes.events).isEmpty();
    }

    @Test
    void duplicateInputPathsCompareLiterally() {
      String doc = documents.add(bytes("x"));

      ToolCallResult duplicate = calls.handle(exec(null, "ls", null,
          List.of(new Input("data.csv", doc), new Input("data.csv", doc)), null));
      ToolCallResult differentSpelling = calls.handle(exec(null, "ls", null,
          List.of(new Input("data.csv", doc), new Input("./data.csv", doc)), null));

      assertThat(duplicate).isEqualTo(
          ToolCallResult.error(null, "DUPLICATE_PATH", "The input path data.csv appears twice."));
      assertThat(differentSpelling.status()).isEqualTo("ok");
    }

    @Test
    void inputLargerThan8MiB() {
      String small = documents.add(bytes("x"));
      String big = documents.add(new byte[MIB_8 + 1]);

      ToolCallResult result = calls.handle(exec(null, "ls", null,
          List.of(new Input("small.txt", small), new Input("big.bin", big)), null));

      assertThat(result.status()).isEqualTo("error");
      assertThat(result.error().code()).isEqualTo("DOCUMENT_TOO_LARGE");
      assertThat(result.handle()).isNull();
      assertThat(sandboxes.events).as("no sandbox is created for a call that fails its checks").isEmpty();
    }

    @Test
    void inputOfExactly8MiBIsAccepted() {
      String max = documents.add(new byte[MIB_8]);

      assertThat(calls.handle(exec(null, "ls", null, List.of(new Input("max.bin", max)), null)).status())
          .isEqualTo("ok");
    }
  }

  @Nested
  class Timeouts {

    @ParameterizedTest
    @CsvSource(
        nullValues = "NULL",
        value = {"NULL, 60, PT1M", "'', 60, PT1M", "PT90S, 90, PT1M30S", "PT4M, 240, PT4M", "PT10M, 240, PT4M",
            "P1D, 240, PT4M", "PT0.5S, 1, PT1S", "PT1S, 1, PT1S"})
    void appliedTimeoutIsNormalized(String requested, long runSeconds, String reported) {
      ToolCallResult result = calls.handle(exec(null, "sleep", requested, null, null));

      assertThat(result.result().timeout()).isEqualTo(reported);
      assertThat(sandboxes.events).contains("exec sleep " + runSeconds + "s");
    }

    @Test
    void timedOutCommandHasNullExitCodeAndEmptyOutputButOutputsAreStillRead() {
      sandboxes.commands = (command, timeout) -> new CommandOutcome(137, "partial", true, true);
      calls.handle(ToolCall.exec("key-1", null, "true"));
      sandboxes.sandbox("handle-1").files.put("partial.txt", bytes("half"));

      ToolCallResult result = calls.handle(exec("handle-1", "slow", "PT2M", null, List.of("partial.txt")));

      var exec = result.result();
      assertThat(exec.timedOut()).isTrue();
      assertThat(exec.exitCode()).isNull();
      assertThat(exec.output()).isEmpty();
      assertThat(exec.truncated()).isFalse();
      assertThat(exec.timeout()).isEqualTo("PT2M");
      assertThat(text(exec.outputs().getFirst())).isEqualTo("half");
    }
  }

  @Nested
  class Exec {

    @Test
    void createsTheSandboxAndRunsTheCommand() {
      sandboxes.commands = (command, timeout) -> new CommandOutcome(0, "42\n", false, false);

      ToolCallResult result = calls.handle(ToolCall.exec("key-1", null, "python3 -c 'print(6 * 7)'"));

      assertThat(result.status()).isEqualTo("ok");
      assertThat(result.handle()).isEqualTo("handle-1");
      assertThat(result.result()).isEqualTo(
          new ToolCallResult.ExecResult(0, "42\n", false, false, "PT1M", List.of()));
    }

    @Test
    void sameRequestKeyGetsTheSameSandbox() {
      String first = calls.handle(ToolCall.exec("key-1", null, "true")).handle();
      String retried = calls.handle(ToolCall.exec("key-1", null, "true")).handle();
      String other = calls.handle(new ToolCall("exec", "key-2", null, "true", null, null, null)).handle();

      assertThat(retried).isEqualTo(first);
      assertThat(other).isNotEqualTo(first);
    }

    @Test
    void runsTheStepsInProtocolOrder() {
      String script = documents.add(bytes("print(1)"));
      String data = documents.add(bytes("1,2"));
      sandboxes.commands = (command, timeout) -> {
        sandboxes.sandbox("handle-1").files.put("report.txt", bytes("done"));
        return new CommandOutcome(0, "", false, false);
      };

      ToolCallResult result = calls.handle(exec(null, "python3 a.py", "PT2M",
          List.of(new Input("a.py", script), new Input("data/in.csv", data)), List.of("report.txt", "missing.txt")));

      assertThat(sandboxes.events).containsExactly(
          "create key-1", "write a.py", "write data/in.csv", "exec python3 a.py 120s",
          "stat report.txt", "read report.txt", "stat missing.txt");
      assertThat(result.result().outputs()).hasSize(2);
      assertThat(text(result.result().outputs().get(0))).isEqualTo("done");
      assertThat(result.result().outputs().get(1)).isEqualTo(
          OutputEntry.error("missing.txt", "FILE_NOT_FOUND", "File missing.txt not found"));
    }

    @Test
    void outputsOnlyCallCreatesTheSandboxAndAlwaysHasAHandle() {
      ToolCallResult result = calls.handle(exec(null, null, null, null, List.of("nothing.txt")));

      assertThat(result.status()).isEqualTo("ok");
      assertThat(result.handle()).isEqualTo("handle-1");
      assertThat(result.result().exitCode()).isNull();
      assertThat(result.result().output()).isEmpty();
      assertThat(result.result().outputs().getFirst().error().code()).isEqualTo("FILE_NOT_FOUND");
      assertThat(sandboxes.events).doesNotContain("exec");
    }

    @Test
    void outputFailuresAffectOnlyTheirOwnEntry() {
      calls.handle(ToolCall.exec("key-1", null, "true"));
      var sandbox = sandboxes.sandbox("handle-1");
      sandbox.files.put("ok.txt", bytes("fine"));
      sandbox.directories.add("folder");
      sandbox.files.put("huge.bin", bytes("x"));
      sandbox.reportedSizes.put("huge.bin", (long) MIB_8 + 1);
      sandbox.files.put("escape", bytes("x"));
      sandbox.rejected.add("escape");

      ToolCallResult result = calls.handle(exec("handle-1", null, null, null,
          List.of("ok.txt", "folder", "huge.bin", "/abs", "escape", "gone.txt")));

      assertThat(result.status()).isEqualTo("ok");
      List<OutputEntry> outputs = result.result().outputs();
      assertThat(text(outputs.get(0))).isEqualTo("fine");
      assertThat(outputs.get(1).error()).isEqualTo(new Failure("NOT_A_FILE", "Path folder is not a file"));
      assertThat(outputs.get(2).error().code()).isEqualTo("DOCUMENT_TOO_LARGE");
      assertThat(outputs.get(3).error().code()).isEqualTo("INVALID_PATH");
      assertThat(outputs.get(4).error().code()).isEqualTo("INVALID_PATH");
      assertThat(outputs.get(5).error()).isEqualTo(new Failure("FILE_NOT_FOUND", "File gone.txt not found"));
      assertThat(sandboxes.events).as("an oversized output is not read").doesNotContain("read huge.bin");
    }

    @Test
    void inputRejectedByTheSandboxStopsTheCallBeforeTheCommand() {
      calls.handle(ToolCall.exec("key-1", null, "true"));
      sandboxes.sandbox("handle-1").rejected.add("link/a.txt");
      sandboxes.events.clear();
      String doc = documents.add(bytes("x"));

      ToolCallResult result = calls.handle(exec("handle-1", "cat link/a.txt", null,
          List.of(new Input("link/a.txt", doc)), null));

      assertThat(result.error().code()).isEqualTo("INVALID_PATH");
      assertThat(result.handle()).isEqualTo("handle-1");
      assertThat(sandboxes.events).noneMatch(event -> event.startsWith("exec"));
    }

    @Test
    void outputLongerThan30000CharactersKeepsTheTail() {
      String output = "start" + "é".repeat(30_000);
      sandboxes.commands = (command, timeout) -> new CommandOutcome(0, output, false, false);

      var result = calls.handle(ToolCall.exec("key-1", null, "cat big")).result();

      assertThat(result.truncated()).isTrue();
      assertThat(result.output()).isEqualTo("é".repeat(30_000));
    }

    @Test
    void sandboxTruncationIsReported() {
      sandboxes.commands = (command, timeout) -> new CommandOutcome(0, "tail", false, true);

      assertThat(calls.handle(ToolCall.exec("key-1", null, "cat big")).result().truncated()).isTrue();
    }

    @Test
    void nonZeroExitIsAnOkResult() {
      sandboxes.commands = (command, timeout) -> new CommandOutcome(2, "no such file\n", false, false);

      ToolCallResult result = calls.handle(ToolCall.exec("key-1", null, "cat nope"));

      assertThat(result.status()).isEqualTo("ok");
      assertThat(result.result().exitCode()).isEqualTo(2);
    }

    @Test
    void documentsAreReadBeforeTheSandboxIsCreated() {
      List<String> order = new ArrayList<>();
      DocumentStore recording = new DocumentStore() {
        @Override
        public byte[] readAtMost(Object reference, int limit) {
          order.add("read document");
          return Arrays.copyOf(bytes("x"), 1);
        }

        @Override
        public Object create(String path, byte[] content) {
          return "doc";
        }
      };
      SandboxService service = new FakeSandboxService() {
        @Override
        public Sandbox create(String requestKey) {
          order.add("create sandbox");
          return super.create(requestKey);
        }
      };

      new SandboxCalls(service, recording).handle(exec(null, "ls", null, List.of(new Input("a", "ref")), null));

      assertThat(order).containsExactly("read document", "create sandbox");
    }
  }

  @Nested
  class GoneSandboxes {

    @Test
    void unknownHandleIsGoneWithTheSentHandle() {
      assertThat(calls.handle(ToolCall.exec("key-1", "handle-unknown", "ls")))
          .isEqualTo(ToolCallResult.error("handle-unknown", "SANDBOX_GONE", "The sandbox has ended."));
    }

    @Test
    void sandboxEndingDuringTheCallIsGone() {
      calls.handle(ToolCall.exec("key-1", null, "true"));
      sandboxes.sandbox("handle-1").goneAfterCommand = true;

      ToolCallResult result = calls.handle(exec("handle-1", "true", null, null, List.of("out.txt")));

      assertThat(result).isEqualTo(ToolCallResult.error("handle-1", "SANDBOX_GONE", "The sandbox has ended."));
    }

    @Test
    void goneSandboxIsNeverCreatedAgainForItsHandle() {
      calls.handle(ToolCall.exec("key-1", null, "true"));
      sandboxes.gone.add("handle-1");
      sandboxes.events.clear();

      calls.handle(ToolCall.exec("key-1", "handle-1", "true"));

      assertThat(sandboxes.events).containsExactly("open handle-1");
    }
  }
}
