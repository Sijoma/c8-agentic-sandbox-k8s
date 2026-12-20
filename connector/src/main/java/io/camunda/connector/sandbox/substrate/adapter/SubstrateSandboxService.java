package io.camunda.connector.sandbox.substrate.adapter;

import io.camunda.connector.sandbox.substrate.adapter.ActorApi.ActorExistsException;
import io.camunda.connector.sandbox.substrate.adapter.ActorApi.ActorRecord;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Sandboxes as Substrate actors (SPEC.md section 5): one actor per request key, a handle of
 * {@code atespace/actorName/uid}, and tombstones for ended sandboxes. A posture with rules gives each new sandbox an
 * egress policy (SPEC.md 7.2); without one, a sandbox has no network.
 */
public final class SubstrateSandboxService implements SandboxService {

  /** The worker selector label that marks an ended sandbox. No worker pool carries it, so no worker resumes it. */
  public static final String TOMBSTONE_LABEL = "camunda.io/tombstone";

  static final Map<String, String> TOMBSTONE = Map.of(TOMBSTONE_LABEL, "true");

  private final ActorApi actors;
  private final SandboxdClient sandboxd;
  private final String atespace;
  private final String template;
  private final Posture posture;
  private final SandboxLimits limits;
  private final ActorCounts counts;
  private final Duration lifetime;
  private final Clock clock;

  public SubstrateSandboxService(
      ActorApi actors, SandboxdClient sandboxd, String atespace, String template, Duration lifetime, Clock clock) {
    this(actors, sandboxd, atespace, template, Posture.NONE, lifetime, clock);
  }

  /** Sandboxes with a posture; the posture's template, if it names one, replaces {@code template}. */
  public SubstrateSandboxService(ActorApi actors, SandboxdClient sandboxd, String atespace, String template,
      Posture posture, Duration lifetime, Clock clock) {
    this(actors, sandboxd, atespace, template, posture, SandboxLimits.NONE, null, lifetime, clock);
  }

  /**
   * Sandboxes with a posture and limits per Camunda cluster. {@code counts} lists the atespace's actors for the limits;
   * share one across the postures of a runtime. It may be null without limits.
   */
  public SubstrateSandboxService(ActorApi actors, SandboxdClient sandboxd, String atespace, String template,
      Posture posture, SandboxLimits limits, ActorCounts counts, Duration lifetime, Clock clock) {
    this.limits = Objects.requireNonNull(limits);
    if (limits.any()) {
      Objects.requireNonNull(counts, "counts, with limits");
    }
    this.counts = counts;
    this.actors = Objects.requireNonNull(actors);
    this.sandboxd = Objects.requireNonNull(sandboxd);
    this.atespace = Objects.requireNonNull(atespace);
    this.posture = Objects.requireNonNull(posture);
    this.template = posture.templateOr(Objects.requireNonNull(template));
    this.lifetime = Objects.requireNonNull(lifetime);
    this.clock = Objects.requireNonNull(clock);
  }

  /** {@code "sbx-"} and the first 32 hex characters of the SHA-256 of the request key: a valid DNS label. */
  public static String actorName(String requestKey) {
    try {
      byte[] hash = MessageDigest.getInstance("SHA-256").digest(requestKey.getBytes(StandardCharsets.UTF_8));
      return "sbx-" + HexFormat.of().formatHex(hash).substring(0, 32);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  @Override
  public Sandbox create(String requestKey) {
    String name = actorName(requestKey);
    checkSandboxLimit(name);
    ActorRecord actor;
    try {
      actor = actors.create(name, template);
    } catch (ActorExistsException exists) {
      actor = actors.get(name).orElseGet(() -> actors.create(name, template));
    }
    String handle = handle(actor);
    if (isEnded(actor)) {
      throw new SandboxGoneException(handle);
    }
    if (!template.equals(actor.template())) {
      throw new IllegalStateException(
          "creation parameters changed for this request key: actor " + name + " uses template " + actor.template()
              + ", this connector creates " + template);
    }
    // Before the first command: until the policy exists the sandbox has no network, so a failure here fails closed,
    // and the retried job creates it again (an existing policy counts as created).
    if (!posture.rules().isEmpty()) {
      actors.createEgressPolicy(name, posture.rules());
    }
    checkRunningLimit(actor);
    return new ActorSandbox(handle, name);
  }

  @Override
  public Sandbox open(String handle) {
    Ref ref = Ref.parse(handle).filter(r -> r.atespace().equals(atespace)).orElse(null);
    if (ref == null) {
      throw new SandboxGoneException(handle);
    }
    ActorRecord actor = actors.get(ref.name()).orElse(null);
    if (actor == null || !actor.uid().equals(ref.uid()) || isEnded(actor)) {
      throw new SandboxGoneException(handle);
    }
    checkRunningLimit(actor);
    return new ActorSandbox(handle, ref.name());
  }

  @Override
  public void terminate(String handle) {
    Ref ref = Ref.parse(handle).filter(r -> r.atespace().equals(atespace)).orElse(null);
    if (ref == null) {
      return;
    }
    ActorRecord actor = actors.get(ref.name()).orElse(null);
    if (actor == null || !actor.uid().equals(ref.uid())) {
      return;
    }
    if (!isTombstoned(actor)) {
      actors.setWorkerSelector(ref.name(), ref.uid(), TOMBSTONE);
    }
    if (actor.running()) {
      actors.suspend(ref.name());
    }
  }

  @Override
  public String end(String requestKey) {
    String name = actorName(requestKey);
    ActorRecord actor = actors.get(name).orElse(null);
    if (actor == null) {
      return null;
    }
    if (!isTombstoned(actor)) {
      actors.setWorkerSelector(name, actor.uid(), TOMBSTONE);
    }
    if (actor.running()) {
      actors.suspend(name);
    }
    return handle(actor);
  }

  /** A new sandbox waits while the cluster has {@code maxSandboxes} that have not ended; an existing one is reused. */
  private void checkSandboxLimit(String name) {
    if (limits.maxSandboxes() == 0) {
      return;
    }
    List<ActorRecord> all = counts.actors();
    if (all.stream().anyMatch(a -> a.name().equals(name))) {
      return;
    }
    long live = all.stream().filter(a -> !isEnded(a)).count();
    if (live >= limits.maxSandboxes()) {
      throw new SandboxLimits.LimitReachedException(
          "this Camunda cluster has " + live + " sandboxes, its limit is " + limits.maxSandboxes()
              + "; a sandbox ends with its terminate step or its lifetime");
    }
  }

  /** A request that would resume this sandbox waits while {@code maxRunning} others run. A running one is used. */
  private void checkRunningLimit(ActorRecord actor) {
    if (limits.maxRunning() == 0 || actor.running()) {
      return;
    }
    long running = counts.actors().stream().filter(a -> a.running() && !a.name().equals(actor.name())).count();
    if (running >= limits.maxRunning()) {
      throw new SandboxLimits.LimitReachedException(
          "this Camunda cluster runs " + running + " sandboxes, its limit is " + limits.maxRunning()
              + "; idle sandboxes are suspended and free their place");
    }
  }

  private boolean isEnded(ActorRecord actor) {
    return isTombstoned(actor) || clock.instant().isAfter(actor.createTime().plus(lifetime));
  }

  private static boolean isTombstoned(ActorRecord actor) {
    return "true".equals(actor.workerSelector().get(TOMBSTONE_LABEL));
  }

  private String handle(ActorRecord actor) {
    return atespace + "/" + actor.name() + "/" + actor.uid();
  }

  /** The parts of a handle. */
  record Ref(String atespace, String name, String uid) {
    static Optional<Ref> parse(String handle) {
      String[] parts = handle == null ? new String[0] : handle.split("/", -1);
      if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
        return Optional.empty();
      }
      return Optional.of(new Ref(parts[0], parts[1], parts[2]));
    }
  }

  private final class ActorSandbox implements Sandbox {
    private final String handle;
    private final String actor;

    ActorSandbox(String handle, String actor) {
      this.handle = handle;
      this.actor = actor;
    }

    @Override
    public String handle() {
      return handle;
    }

    @Override
    public void write(String path, byte[] content) {
      sandboxd.write(actor, path, content);
    }

    @Override
    public CommandOutcome exec(String command, long timeoutSeconds) {
      return sandboxd.exec(actor, command, timeoutSeconds);
    }

    @Override
    public FileStat stat(String path) {
      return sandboxd.stat(actor, path);
    }

    @Override
    public ReadOutcome read(String path) {
      return sandboxd.read(actor, path);
    }
  }
}
