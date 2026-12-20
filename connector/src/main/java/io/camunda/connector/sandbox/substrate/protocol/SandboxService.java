package io.camunda.connector.sandbox.substrate.protocol;

/**
 * Where sandboxes live. Implementations map these calls to a sandbox service; the protocol rules stay in
 * {@link SandboxCalls}.
 *
 * <p>A failure that is not one of the documented outcomes is thrown as an unchecked exception. It is not a protocol
 * result: the job fails and retries, and an incident shows the cause when retries run out.
 */
public interface SandboxService {

  /**
   * Returns the sandbox for the request key, creating it if needed. Creation is idempotent: the same key always gives
   * the same sandbox while it lives.
   *
   * @throws SandboxGoneException if the sandbox under this key has ended
   */
  Sandbox create(String requestKey);

  /**
   * Returns the sandbox of a handle.
   *
   * @throws SandboxGoneException if it has ended or never existed
   */
  Sandbox open(String handle);

  /** Ends the sandbox of a handle. Ending a sandbox that is already gone succeeds. */
  void terminate(String handle);

  /**
   * Ends the sandbox under a request key and returns its handle, or {@code null} if the key has none. Ending a sandbox
   * that is already gone succeeds.
   */
  String end(String requestKey);

  /** One live sandbox. Every method may throw {@link SandboxGoneException}. */
  interface Sandbox {

    String handle();

    /**
     * Writes a file, creating parent directories.
     *
     * @throws PathRejectedException if the sandbox rejects the path, for example a symlink out of the workspace
     */
    void write(String path, byte[] content);

    /** Runs a command for at most {@code timeoutSeconds}. */
    CommandOutcome exec(String command, long timeoutSeconds);

    /** Describes a path without reading it. */
    FileStat stat(String path);

    /** Reads a file of at most {@link Protocol#MAX_FILE_BYTES}. */
    ReadOutcome read(String path);
  }

  /** What a command did. {@code exitCode} is {@code null} after a timeout. */
  record CommandOutcome(Integer exitCode, String output, boolean timedOut, boolean truncated) {}

  /** What a path is. */
  sealed interface FileStat {
    record Missing() implements FileStat {}

    record RegularFile(long size) implements FileStat {}

    /** A directory or another non-regular file. */
    record NotAFile() implements FileStat {}

    record Rejected() implements FileStat {}
  }

  /** The result of reading a path. */
  sealed interface ReadOutcome {
    record Content(byte[] bytes) implements ReadOutcome {}

    record Missing() implements ReadOutcome {}

    record NotAFile() implements ReadOutcome {}

    record TooLarge() implements ReadOutcome {}

    record Rejected() implements ReadOutcome {}
  }

  /** The sandbox has ended. {@code handle} is the handle of the ended sandbox. */
  final class SandboxGoneException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final String handle;

    public SandboxGoneException(String handle) {
      super("sandbox " + handle + " has ended");
      this.handle = handle;
    }

    public String handle() {
      return handle;
    }
  }

  /** The sandbox rejected a path that passed the protocol's lexical rules. */
  final class PathRejectedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public PathRejectedException(String path) {
      super("path rejected by the sandbox: " + path);
    }
  }
}
