package io.camunda.connector.sandbox.substrate.protocol;

import java.util.List;

/**
 * The {@code toolCall} input of the sandbox protocol. Fields are as sent: the protocol rules about blank and empty values
 * are applied when the call is checked, not here.
 *
 * @param operation {@code exec} or {@code terminate}
 * @param requestKey identifies the sandbox to create, or to end without a handle; absent or blank means the
 *     caller's default sandbox
 * @param handle the sandbox of an earlier result, or {@code null}
 * @param command the shell command, or {@code null}
 * @param timeout an ISO 8601 duration, or {@code null}
 * @param inputs files to write before the command, or {@code null}
 * @param outputs paths to read after the command, or {@code null}
 */
public record ToolCall(
    String operation,
    String requestKey,
    String handle,
    String command,
    String timeout,
    List<Input> inputs,
    List<String> outputs) {

  /**
   * One file to write before the command.
   *
   * @param path the path relative to the working directory of the command
   * @param document the document reference; its type belongs to the {@link DocumentStore}
   */
  public record Input(String path, Object document) {}

  public static ToolCall exec(String requestKey, String handle, String command) {
    return new ToolCall("exec", requestKey, handle, command, null, null, null);
  }

  public static ToolCall terminate(String handle) {
    return new ToolCall("terminate", null, handle, null, null, null, null);
  }
}
