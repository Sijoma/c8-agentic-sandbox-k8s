package io.camunda.connector.sandbox.substrate.protocol;

import static io.camunda.connector.sandbox.substrate.protocol.Protocol.isBlank;

import io.camunda.connector.sandbox.substrate.protocol.SandboxService.CommandOutcome;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.FileStat;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.PathRejectedException;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.ReadOutcome;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.Sandbox;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.SandboxGoneException;
import io.camunda.connector.sandbox.substrate.protocol.ToolCall.Input;
import io.camunda.connector.sandbox.substrate.protocol.ToolCallResult.ExecResult;
import io.camunda.connector.sandbox.substrate.protocol.ToolCallResult.OutputEntry;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The connector side of the sandbox protocol: checks a {@link ToolCall}, runs it against a {@link SandboxService} in
 * the protocol's order, and returns the {@link ToolCallResult}.
 *
 * <p>A failure that no protocol code names is thrown, never returned: the job fails and an incident shows the cause.
 */
public final class SandboxCalls {

  private final SandboxService sandboxes;
  private final DocumentStore documents;

  public SandboxCalls(SandboxService sandboxes, DocumentStore documents) {
    this.sandboxes = Objects.requireNonNull(sandboxes);
    this.documents = Objects.requireNonNull(documents);
  }

  public ToolCallResult handle(ToolCall call) {
    Objects.requireNonNull(call, "toolCall");
    String operation = call.operation();
    if ("exec".equals(operation)) {
      return exec(call);
    }
    if ("terminate".equals(operation)) {
      return terminate(call);
    }
    return ToolCallResult.error(
        blankToNull(call.handle()), Protocol.UNSUPPORTED_OPERATION, Protocol.unsupportedOperation(operation));
  }

  /** Ends the sandbox of the handle, or without one, the sandbox under the request key. */
  private ToolCallResult terminate(ToolCall call) {
    String handle = blankToNull(call.handle());
    if (handle != null) {
      sandboxes.terminate(handle);
      return ToolCallResult.terminated(handle);
    }
    return ToolCallResult.terminated(sandboxes.end(requestKey(call)));
  }

  /** The request key, {@code ""} if absent: a caller that names no sandbox gets its default one. */
  static String requestKey(ToolCall call) {
    return isBlank(call.requestKey()) ? "" : call.requestKey();
  }

  private ToolCallResult exec(ToolCall call) {
    String sentHandle = blankToNull(call.handle());
    String command = isBlank(call.command()) ? null : call.command();
    List<Input> inputs = call.inputs() == null ? List.of() : call.inputs();
    List<String> outputs = call.outputs() == null ? List.of() : call.outputs();

    // Step 1: check the whole call before any sandbox work.
    if (command == null && inputs.isEmpty() && outputs.isEmpty()) {
      return ToolCallResult.error(sentHandle, Protocol.INVALID_REQUEST, Protocol.NOTHING_TO_DO);
    }
    if (command == null && !inputs.isEmpty()) {
      return ToolCallResult.error(sentHandle, Protocol.INVALID_REQUEST, Protocol.INPUTS_NEED_COMMAND);
    }
    Duration timeout = appliedTimeout(call.timeout());
    if (timeout == null) {
      return ToolCallResult.error(sentHandle, Protocol.INVALID_REQUEST, Protocol.BAD_TIMEOUT);
    }
    for (Input input : inputs) {
      if (input == null || input.path() == null || input.document() == null) {
        return ToolCallResult.error(sentHandle, Protocol.INVALID_REQUEST, Protocol.INPUT_NEEDS_PATH_AND_DOCUMENT);
      }
    }
    Set<String> seen = new HashSet<>();
    for (Input input : inputs) {
      if (!Protocol.isValidPath(input.path())) {
        return ToolCallResult.error(sentHandle, Protocol.INVALID_PATH, Protocol.BAD_PATH);
      }
      if (!seen.add(input.path())) {
        return ToolCallResult.error(sentHandle, Protocol.DUPLICATE_PATH, Protocol.duplicatePath(input.path()));
      }
    }
    List<byte[]> contents = new ArrayList<>(inputs.size());
    for (Input input : inputs) {
      byte[] content = documents.readAtMost(input.document(), Protocol.MAX_FILE_BYTES + 1);
      if (content.length > Protocol.MAX_FILE_BYTES) {
        return ToolCallResult.error(sentHandle, Protocol.DOCUMENT_TOO_LARGE, Protocol.tooLarge(input.path()));
      }
      contents.add(content);
    }

    // Step 2: open or create the sandbox.
    Sandbox sandbox;
    try {
      sandbox = sentHandle != null ? sandboxes.open(sentHandle) : sandboxes.create(requestKey(call));
    } catch (SandboxGoneException gone) {
      return gone(sentHandle != null ? sentHandle : gone.handle());
    }
    String handle = sandbox.handle();

    try {
      // Step 3: write the inputs. An error stops the call before the command runs.
      for (int i = 0; i < inputs.size(); i++) {
        try {
          sandbox.write(inputs.get(i).path(), contents.get(i));
        } catch (PathRejectedException rejected) {
          return ToolCallResult.error(handle, Protocol.INVALID_PATH, Protocol.BAD_PATH);
        }
      }

      // Step 4: run the command.
      CommandOutcome outcome = command == null ? null : sandbox.exec(command, timeout.toSeconds());

      // Step 5: read the outputs, also after a timeout. A failure affects only its own entry.
      List<OutputEntry> entries = new ArrayList<>(outputs.size());
      for (String path : outputs) {
        entries.add(readOutput(sandbox, path));
      }
      return ToolCallResult.ok(handle, execResult(outcome, timeout, entries));
    } catch (SandboxGoneException gone) {
      return gone(handle);
    }
  }

  private OutputEntry readOutput(Sandbox sandbox, String path) {
    if (!Protocol.isValidPath(path)) {
      return OutputEntry.error(path, Protocol.INVALID_PATH, Protocol.BAD_PATH);
    }
    FileStat stat = sandbox.stat(path);
    switch (stat) {
      case FileStat.Missing m -> {
        return OutputEntry.error(path, Protocol.FILE_NOT_FOUND, Protocol.fileNotFound(path));
      }
      case FileStat.NotAFile n -> {
        return OutputEntry.error(path, Protocol.NOT_A_FILE, Protocol.notAFile(path));
      }
      case FileStat.Rejected r -> {
        return OutputEntry.error(path, Protocol.INVALID_PATH, Protocol.BAD_PATH);
      }
      case FileStat.RegularFile file -> {
        if (file.size() > Protocol.MAX_FILE_BYTES) {
          return OutputEntry.error(path, Protocol.DOCUMENT_TOO_LARGE, Protocol.tooLarge(path));
        }
      }
    }
    // The file can change between the stat and the read; map the read outcome too.
    return switch (sandbox.read(path)) {
      case ReadOutcome.Content content -> {
        if (content.bytes().length > Protocol.MAX_FILE_BYTES) {
          yield OutputEntry.error(path, Protocol.DOCUMENT_TOO_LARGE, Protocol.tooLarge(path));
        }
        yield OutputEntry.document(path, documents.create(path, content.bytes()));
      }
      case ReadOutcome.Missing m -> OutputEntry.error(path, Protocol.FILE_NOT_FOUND, Protocol.fileNotFound(path));
      case ReadOutcome.NotAFile n -> OutputEntry.error(path, Protocol.NOT_A_FILE, Protocol.notAFile(path));
      case ReadOutcome.TooLarge t -> OutputEntry.error(path, Protocol.DOCUMENT_TOO_LARGE, Protocol.tooLarge(path));
      case ReadOutcome.Rejected r -> OutputEntry.error(path, Protocol.INVALID_PATH, Protocol.BAD_PATH);
    };
  }

  private static ExecResult execResult(CommandOutcome outcome, Duration timeout, List<OutputEntry> entries) {
    String applied = timeout.toString();
    if (outcome == null) {
      return new ExecResult(null, "", false, false, applied, entries);
    }
    if (outcome.timedOut()) {
      return new ExecResult(null, "", true, false, applied, entries);
    }
    String output = outcome.output() == null ? "" : outcome.output();
    boolean truncated = outcome.truncated();
    int characters = output.codePointCount(0, output.length());
    if (characters > Protocol.MAX_OUTPUT_CHARS) {
      output = output.substring(output.offsetByCodePoints(0, characters - Protocol.MAX_OUTPUT_CHARS));
      truncated = true;
    }
    return new ExecResult(outcome.exitCode(), output, false, truncated, applied, entries);
  }

  /**
   * The timeout the command runs with, or {@code null} if the value is invalid. Blank means the default; longer than
   * the maximum means the maximum; a fraction of a second rounds up to whole seconds, the unit the sandbox runs with.
   */
  static Duration appliedTimeout(String value) {
    if (isBlank(value)) {
      return Duration.ofSeconds(Protocol.DEFAULT_TIMEOUT_SECONDS);
    }
    Duration requested;
    try {
      requested = Duration.parse(value.strip());
    } catch (DateTimeParseException e) {
      return null;
    }
    if (requested.isZero() || requested.isNegative()) {
      return null;
    }
    long seconds = requested.toSeconds() + (requested.getNano() > 0 ? 1 : 0);
    return Duration.ofSeconds(Math.min(seconds, Protocol.MAX_TIMEOUT_SECONDS));
  }

  private static ToolCallResult gone(String handle) {
    return ToolCallResult.error(handle, Protocol.SANDBOX_GONE, Protocol.GONE);
  }

  private static String blankToNull(String value) {
    return isBlank(value) ? null : value;
  }
}
