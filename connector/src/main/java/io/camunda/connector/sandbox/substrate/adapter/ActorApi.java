package io.camunda.connector.sandbox.substrate.adapter;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The Substrate actor operations the connector needs, in one atespace. {@link GrpcActorApi} implements it over the
 * ate-api gRPC API.
 *
 * <p>Transport failures (unavailable, deadline exceeded, unauthenticated) are thrown as unchecked exceptions; they are
 * not sandbox outcomes.
 */
public interface ActorApi {

  Optional<ActorRecord> get(String name);

  /** Every actor in the atespace, for the sandbox limits. */
  List<ActorRecord> list();

  /**
   * Creates an actor from a template.
   *
   * @throws ActorExistsException if an actor with this name exists
   */
  ActorRecord create(String name, String template);

  /**
   * Replaces the worker selector of the actor with this name and uid. Does nothing if the actor is gone or has another
   * uid. Retries on a concurrent update.
   */
  void setWorkerSelector(String name, String uid, Map<String, String> matchLabels);

  /** Suspends a running actor. A suspended actor is returned as it is. */
  void suspend(String name);

  /**
   * Creates the actor's egress policy from a posture's rules. An existing policy counts as created (SPEC.md 6.1), so a
   * retried job can call it again.
   */
  void createEgressPolicy(String name, List<Posture.Rule> rules);

  /** What the connector reads from an actor. */
  record ActorRecord(
      String name,
      String uid,
      Instant createTime,
      String template,
      Map<String, String> workerSelector,
      boolean running) {}

  final class ActorExistsException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public ActorExistsException(String name) {
      super("actor " + name + " exists");
    }
  }
}
