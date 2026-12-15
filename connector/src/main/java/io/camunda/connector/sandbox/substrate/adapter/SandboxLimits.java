package io.camunda.connector.sandbox.substrate.adapter;

/**
 * Limits per Camunda cluster, that is per connectors runtime and its atespace (docs/demo/tenancy-and-limits.md). Zero
 * means no limit. Checked by the connector, so they are soft: two replicas can pass a check at the same moment.
 *
 * @param maxSandboxes sandboxes that exist and have not ended; a new one waits beyond it
 * @param maxRunning sandboxes running at once; a request that would resume another one waits beyond it
 */
public record SandboxLimits(int maxSandboxes, int maxRunning) {

  public static final SandboxLimits NONE = new SandboxLimits(0, 0);

  public SandboxLimits {
    if (maxSandboxes < 0 || maxRunning < 0) {
      throw new IllegalArgumentException("sandbox limits are zero (none) or positive");
    }
  }

  boolean any() {
    return maxSandboxes > 0 || maxRunning > 0;
  }

  /** A call that would go over a limit. Retryable: running sandboxes are suspended when idle, ended ones deleted. */
  public static final class LimitReachedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public LimitReachedException(String message) {
      super(message);
    }
  }
}
