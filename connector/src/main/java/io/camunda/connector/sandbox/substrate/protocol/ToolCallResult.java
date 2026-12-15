package io.camunda.connector.sandbox.substrate.protocol;

import java.util.List;

/**
 * The result of a sandbox call. An {@code ok} exec result has a {@code result}; an error result has an {@code error}; a
 * terminate result has neither.
 */
public record ToolCallResult(String status, String handle, ExecResult result, Failure error) {

  public static final String OK = "ok";
  public static final String ERROR = "error";

  public static ToolCallResult ok(String handle, ExecResult result) {
    return new ToolCallResult(OK, handle, result, null);
  }

  public static ToolCallResult terminated(String handle) {
    return new ToolCallResult(OK, handle, null, null);
  }

  public static ToolCallResult error(String handle, String code, String message) {
    return new ToolCallResult(ERROR, handle, null, new Failure(code, message));
  }

  /** A protocol error: a code and a message. */
  public record Failure(String code, String message) {}

  /**
   * What an {@code exec} did.
   *
   * @param exitCode {@code null} after a timeout, and for a call without a command
   * @param output the merged output, at most 30,000 characters
   * @param timeout the applied timeout in normalized ISO 8601 form
   */
  public record ExecResult(
      Integer exitCode,
      String output,
      boolean timedOut,
      boolean truncated,
      String timeout,
      List<OutputEntry> outputs) {}

  /** One requested output: a document, or the error that kept the connector from reading it. */
  public record OutputEntry(String path, Object document, Failure error) {

    public static OutputEntry document(String path, Object document) {
      return new OutputEntry(path, document, null);
    }

    public static OutputEntry error(String path, String code, String message) {
      return new OutputEntry(path, null, new Failure(code, message));
    }
  }
}
