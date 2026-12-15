package io.camunda.connector.sandbox.substrate.adapter;

/** Substrate or atenet-router did not give a usable answer. Not a protocol result: the job fails and retries. */
public final class SubstrateUnavailableException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public SubstrateUnavailableException(String message) {
    super(message);
  }

  public SubstrateUnavailableException(String message, Throwable cause) {
    super(message, cause);
  }
}
