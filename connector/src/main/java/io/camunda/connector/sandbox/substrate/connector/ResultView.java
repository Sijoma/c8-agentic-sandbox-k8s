package io.camunda.connector.sandbox.substrate.connector;

import io.camunda.connector.sandbox.substrate.protocol.ToolCallResult;
import io.camunda.connector.sandbox.substrate.protocol.ToolCallResult.ExecResult;
import io.camunda.connector.sandbox.substrate.protocol.ToolCallResult.Failure;
import io.camunda.connector.sandbox.substrate.protocol.ToolCallResult.OutputEntry;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The job result in the protocol's exact shape. An ok exec has {@code result}, an error has {@code error}, a terminate
 * has neither; {@code handle} and {@code exitCode} are always present, also when null; an output entry has either
 * {@code document} or {@code error}.
 */
final class ResultView {

  private ResultView() {}

  static Map<String, Object> of(ToolCallResult result) {
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("status", result.status());
    view.put("handle", result.handle());
    if (result.result() != null) {
      view.put("result", exec(result.result()));
    }
    if (result.error() != null) {
      view.put("error", failure(result.error()));
    }
    return view;
  }

  private static Map<String, Object> exec(ExecResult exec) {
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("exitCode", exec.exitCode());
    view.put("output", exec.output());
    view.put("timedOut", exec.timedOut());
    view.put("truncated", exec.truncated());
    view.put("timeout", exec.timeout());
    view.put("outputs", outputs(exec.outputs()));
    return view;
  }

  private static List<Map<String, Object>> outputs(List<OutputEntry> entries) {
    return entries.stream().map(entry -> {
      Map<String, Object> view = new LinkedHashMap<>();
      view.put("path", entry.path());
      if (entry.error() != null) {
        view.put("error", failure(entry.error()));
      } else {
        view.put("document", entry.document());
      }
      return view;
    }).toList();
  }

  private static Map<String, Object> failure(Failure failure) {
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("code", failure.code());
    view.put("message", failure.message());
    return view;
  }
}
