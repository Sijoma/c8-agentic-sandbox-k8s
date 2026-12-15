package io.camunda.connector.sandbox.substrate.adapter;

import io.camunda.connector.sandbox.substrate.protocol.SandboxService.CommandOutcome;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.FileStat;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.ReadOutcome;

/**
 * The sandboxd HTTP API of one actor, reached through atenet-router. {@link RouterSandboxdClient} implements it.
 *
 * <p>A response that is not a sandboxd answer, such as a router error or a parked request that ran out of budget, is
 * thrown as {@link SubstrateUnavailableException}: the job retries.
 */
public interface SandboxdClient {

  /**
   * Writes a file.
   *
   * @throws io.camunda.connector.sandbox.substrate.protocol.SandboxService.PathRejectedException if sandboxd rejects
   *     the path
   */
  void write(String actor, String path, byte[] content);

  CommandOutcome exec(String actor, String command, long timeoutSeconds);

  FileStat stat(String actor, String path);

  ReadOutcome read(String actor, String path);
}
