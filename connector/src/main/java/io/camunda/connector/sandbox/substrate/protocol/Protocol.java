package io.camunda.connector.sandbox.substrate.protocol;

/** Error codes and exact messages of the sandbox protocol. Constants, not configuration. */
public final class Protocol {

  public static final String SANDBOX_GONE = "SANDBOX_GONE";
  public static final String UNSUPPORTED_OPERATION = "UNSUPPORTED_OPERATION";
  public static final String INVALID_REQUEST = "INVALID_REQUEST";
  public static final String INVALID_PATH = "INVALID_PATH";
  public static final String DUPLICATE_PATH = "DUPLICATE_PATH";
  public static final String DOCUMENT_TOO_LARGE = "DOCUMENT_TOO_LARGE";
  public static final String FILE_NOT_FOUND = "FILE_NOT_FOUND";
  public static final String NOT_A_FILE = "NOT_A_FILE";

  public static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
  public static final int MAX_OUTPUT_CHARS = 30_000;
  public static final long DEFAULT_TIMEOUT_SECONDS = 60;
  public static final long MAX_TIMEOUT_SECONDS = 240;

  public static final String NOTHING_TO_DO =
      "This call has nothing to do. Send a command. Or send outputs to get files that are already in the sandbox.";
  public static final String INPUTS_NEED_COMMAND =
      "Inputs need a command. Send the inputs in the same call as the command that uses them. Add outputs to the same"
          + " call to get the result files.";
  public static final String BAD_TIMEOUT =
      "The timeout must be a positive ISO 8601 duration, for example PT90S. The maximum is PT4M. A larger value is"
          + " changed to PT4M.";
  public static final String INPUT_NEEDS_PATH_AND_DOCUMENT =
      "Each input needs a path and a document handle. To create a file from text, write the file in the command.";
  public static final String BAD_PATH =
      "A path must be relative to the working directory of the command. Do not use an absolute path. Do not use '..' in"
          + " a path.";
  public static final String GONE = "The sandbox has ended.";

  static String duplicatePath(String path) {
    return "The input path " + path + " appears twice.";
  }

  static String unsupportedOperation(String operation) {
    return "Unsupported operation: " + operation;
  }

  static String fileNotFound(String path) {
    return "File " + path + " not found";
  }

  static String notAFile(String path) {
    return "Path " + path + " is not a file";
  }

  static String tooLarge(String path) {
    return "File " + path + " is larger than 8 MiB";
  }

  /** The protocol's path rule: not empty, not absolute, no {@code ..} segment. */
  static boolean isValidPath(String path) {
    if (path == null || path.isEmpty() || path.startsWith("/") || path.indexOf('\0') >= 0) {
      return false;
    }
    for (String segment : path.split("/", -1)) {
      if (segment.equals("..")) {
        return false;
      }
    }
    return true;
  }

  static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private Protocol() {}
}
