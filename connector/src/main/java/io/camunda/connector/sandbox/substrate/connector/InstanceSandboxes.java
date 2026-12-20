package io.camunda.connector.sandbox.substrate.connector;

import io.camunda.connector.sandbox.substrate.protocol.SandboxService;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The sandboxes of one process instance (docs/adr/0010-sandboxes-bound-to-process-instances.md). A request key names a
 * sandbox only within the instance of the job: the key passed on is the process instance key and the request key, so
 * two instances never share a sandbox, whatever keys their models use. With a secret, the key passed on is an
 * HMAC-SHA256 of them, so a sandbox's name cannot be computed without the secret. A handle names a sandbox directly
 * and is not bound: passing one on, for example to a called process, shares its sandbox on purpose.
 */
final class InstanceSandboxes implements SandboxService {

  private final SandboxService sandboxes;
  private final long processInstanceKey;
  private final byte[] secret;

  /**
   * @param secret the slot's name secret, or {@code null} for names anyone can compute from the instance and key
   */
  InstanceSandboxes(SandboxService sandboxes, long processInstanceKey, byte[] secret) {
    this.sandboxes = Objects.requireNonNull(sandboxes);
    this.processInstanceKey = processInstanceKey;
    this.secret = secret == null ? null : secret.clone();
  }

  /**
   * The key a request key stands for in this instance. The process instance key has only digits and ends at the first
   * {@code /}, so no request key can give the key of another instance.
   */
  String key(String requestKey) {
    String scoped = processInstanceKey + "/" + (requestKey == null ? "" : requestKey);
    if (secret == null) {
      return scoped;
    }
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret, "HmacSHA256"));
      return HexFormat.of().formatHex(mac.doFinal(scoped.getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("HmacSHA256 is not available", e);
    }
  }

  @Override
  public Sandbox create(String requestKey) {
    return sandboxes.create(key(requestKey));
  }

  @Override
  public String end(String requestKey) {
    return sandboxes.end(key(requestKey));
  }

  @Override
  public Sandbox open(String handle) {
    return sandboxes.open(handle);
  }

  @Override
  public void terminate(String handle) {
    sandboxes.terminate(handle);
  }
}
