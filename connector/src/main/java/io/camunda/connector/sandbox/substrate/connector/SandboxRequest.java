package io.camunda.connector.sandbox.substrate.connector;

import io.camunda.connector.api.document.Document;
import io.camunda.connector.sandbox.substrate.protocol.ToolCall;
import java.util.List;

/**
 * The job variables the element template maps: {@code data.toolCall}, and {@code data.posture}, the element's network
 * posture by name ({@code none} if absent). Document references arrive as {@link Document}; the connector runtime
 * resolves them while binding.
 */
public record SandboxRequest(Data data) {

  public record Data(ToolCallInput toolCall, String posture) {}

  /** The element's posture, {@code none} if it names none. Not part of the protocol: the model cannot set it. */
  public String posture() {
    return data == null || data.posture() == null || data.posture().isBlank() ? "none" : data.posture().strip();
  }

  public record ToolCallInput(
      String operation,
      String requestKey,
      String handle,
      String command,
      String timeout,
      List<InputFile> inputs,
      List<String> outputs) {}

  public record InputFile(String path, Document document) {}

  /** The protocol's {@link ToolCall}; a missing {@code data.toolCall} is not a protocol call. */
  public ToolCall toToolCall() {
    if (data == null || data.toolCall() == null) {
      throw new IllegalArgumentException("the job has no data.toolCall");
    }
    ToolCallInput in = data.toolCall();
    List<ToolCall.Input> inputs = in.inputs() == null
        ? null
        : in.inputs().stream()
            .map(file -> file == null ? null : new ToolCall.Input(file.path(), file.document()))
            .toList();
    return new ToolCall(in.operation(), in.requestKey(), in.handle(), in.command(), in.timeout(), inputs, in.outputs());
  }
}
