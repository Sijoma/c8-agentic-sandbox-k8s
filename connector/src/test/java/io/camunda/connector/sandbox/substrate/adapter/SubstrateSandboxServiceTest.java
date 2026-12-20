package io.camunda.connector.sandbox.substrate.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.connector.sandbox.substrate.adapter.ActorApi.ActorRecord;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.CommandOutcome;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.FileStat;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.ReadOutcome;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService.SandboxGoneException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class SubstrateSandboxServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-13T12:00:00Z");
  private static final String NAME = "sbx-be2974546978e3739e6d6da85c4be9f3"; // sha256("key-1"), from shasum

  private final FakeActors actors = new FakeActors();
  private final RecordingSandboxd sandboxd = new RecordingSandboxd();
  private final SubstrateSandboxService service = new SubstrateSandboxService(
      actors, sandboxd, "c8-poc", "py312-v1", Duration.ofDays(7), Clock.fixed(NOW, ZoneOffset.UTC));

  @Test
  void actorNameIsAPrefixedHashOfTheRequestKey() {
    assertThat(SubstrateSandboxService.actorName("key-1")).isEqualTo(NAME);
    assertThat(SubstrateSandboxService.actorName("überlong request key ✓"))
        .isEqualTo("sbx-e366d2274d9100d68cbc8fcea5c1c8e1")
        .hasSize(36)
        .matches("[a-z0-9-]+");
  }

  @Test
  void createReturnsAHandleWithAtespaceNameAndUid() {
    assertThat(service.create("key-1").handle()).isEqualTo("c8-poc/" + NAME + "/uid-1");
    assertThat(actors.created).containsExactly(NAME + " from py312-v1");
  }

  @Test
  void createUnderAnExistingKeyReturnsTheSameSandbox() {
    String first = service.create("key-1").handle();

    assertThat(service.create("key-1").handle()).isEqualTo(first);
  }

  @Test
  void createRetriesWhenTheExistingActorVanishesBetweenCreateAndGet() {
    actors.vanishOnNextGet = true;
    actors.put(actor(NAME, "uid-old", NOW, "py312-v1", Map.of()));

    assertThat(service.create("key-1").handle()).startsWith("c8-poc/" + NAME + "/uid-");
  }

  @Test
  void createUnderAKeyWhoseSandboxEndedIsGoneWithThatHandle() {
    actors.put(actor(NAME, "uid-7", NOW, "py312-v1", SubstrateSandboxService.TOMBSTONE));

    assertThatThrownBy(() -> service.create("key-1"))
        .isInstanceOfSatisfying(SandboxGoneException.class,
            gone -> assertThat(gone.handle()).isEqualTo("c8-poc/" + NAME + "/uid-7"));
  }

  @Test
  void createUnderAKeyWhoseSandboxExpiredIsGone() {
    actors.put(actor(NAME, "uid-7", NOW.minus(Duration.ofDays(7)).minusSeconds(1), "py312-v1", Map.of()));

    assertThatThrownBy(() -> service.create("key-1")).isInstanceOf(SandboxGoneException.class);
  }

  @Test
  void actorAtExactlyItsLifetimeIsStillLive() {
    actors.put(actor(NAME, "uid-7", NOW.minus(Duration.ofDays(7)), "py312-v1", Map.of()));

    assertThat(service.create("key-1").handle()).endsWith("/uid-7");
  }

  @Test
  void changedCreationParametersAreAnIncidentNotAResult() {
    actors.put(actor(NAME, "uid-7", NOW, "node22-v1", Map.of()));

    assertThatThrownBy(() -> service.create("key-1"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("creation parameters changed");
  }

  @Test
  void openChecksTheUidSoARecreatedActorIsGone() {
    String handle = service.create("key-1").handle();
    actors.put(actor(NAME, "uid-new", NOW, "py312-v1", Map.of()));

    assertThatThrownBy(() -> service.open(handle)).isInstanceOf(SandboxGoneException.class);
  }

  @Test
  void openOfAMissingOrMalformedOrForeignHandleIsGone() {
    for (String handle : List.of("c8-poc/sbx-x/uid-1", "garbage", "c8-poc//uid", "other/" + NAME + "/uid-1", "a/b/c/d")) {
      assertThatThrownBy(() -> service.open(handle)).as(handle).isInstanceOf(SandboxGoneException.class);
    }
  }

  @Test
  void openOfALiveSandboxRoutesItsCallsToTheActor() {
    String handle = service.create("key-1").handle();

    var sandbox = service.open(handle);
    sandbox.write("a.py", new byte[] {1});
    sandbox.exec("python3 a.py", 60);
    sandbox.stat("out.txt");
    sandbox.read("out.txt");

    assertThat(sandboxd.calls).containsExactly(
        "write " + NAME + " a.py", "exec " + NAME + " python3 a.py 60", "stat " + NAME + " out.txt",
        "read " + NAME + " out.txt");
  }

  @Test
  void terminateTombstonesAndSuspendsARunningActor() {
    String handle = service.create("key-1").handle();
    actors.setRunning(NAME, true);

    service.terminate(handle);

    assertThat(actors.get(NAME).orElseThrow().workerSelector()).containsEntry("camunda.io/tombstone", "true");
    assertThat(actors.suspended).containsExactly(NAME);
    assertThatThrownBy(() -> service.open(handle)).isInstanceOf(SandboxGoneException.class);
    assertThatThrownBy(() -> service.create("key-1")).isInstanceOf(SandboxGoneException.class);
  }

  @Test
  void terminateOfASuspendedActorDoesNotSuspend() {
    String handle = service.create("key-1").handle();

    service.terminate(handle);

    assertThat(actors.suspended).isEmpty();
  }

  @Test
  void terminateOfAGoneMalformedOrRecreatedSandboxDoesNothing() {
    String handle = service.create("key-1").handle();
    actors.put(actor(NAME, "uid-new", NOW, "py312-v1", Map.of()));

    service.terminate(handle);
    service.terminate("c8-poc/sbx-missing/uid");
    service.terminate("garbage");

    assertThat(actors.get(NAME).orElseThrow().workerSelector()).isEmpty();
  }

  @Test
  void endByKeyTombstonesAndSuspendsTheSandboxOfTheKey() {
    String handle = service.create("key-1").handle();
    actors.setRunning(NAME, true);

    assertThat(service.end("key-1")).isEqualTo(handle);

    assertThat(actors.get(NAME).orElseThrow().workerSelector()).containsEntry("camunda.io/tombstone", "true");
    assertThat(actors.suspended).containsExactly(NAME);
    assertThatThrownBy(() -> service.create("key-1")).isInstanceOf(SandboxGoneException.class);
  }

  @Test
  void endByKeyWithoutASandboxDoesNothing() {
    assertThat(service.end("key-never-used")).isNull();
    assertThat(actors.selectorUpdates).isZero();
  }

  @Test
  void terminateTwiceIsHarmless() {
    String handle = service.create("key-1").handle();

    service.terminate(handle);
    service.terminate(handle);

    assertThat(actors.selectorUpdates).isEqualTo(1);
  }

  private static final Posture OPENROUTER = new Posture("openrouter", "py312-data-v2", List.of(
      new Posture.Rule(List.of("eu.openrouter.ai"), List.of(), "Authorization", "Bearer ",
          "ate-secret://k8s.io/default/c8-sandbox-credentials/openrouter/api-key")));

  private SubstrateSandboxService withPosture(Posture posture) {
    return new SubstrateSandboxService(actors, sandboxd, "c8-poc", "py312-v1", posture, Duration.ofDays(7),
        Clock.fixed(NOW, ZoneOffset.UTC));
  }

  @Test
  void aPostureWithRulesGivesTheNewSandboxItsEgressPolicyFromThePosturesTemplate() {
    withPosture(OPENROUTER).create("key-1");

    assertThat(actors.created).containsExactly(NAME + " from py312-data-v2");
    assertThat(actors.policies).containsExactly(NAME + " [[eu.openrouter.ai] key]");
  }

  @Test
  void anExistingSandboxGetsItsPolicyAgainSoARetriedJobCompletesIt() {
    withPosture(OPENROUTER).create("key-1");
    withPosture(OPENROUTER).create("key-1");

    assertThat(actors.created).hasSize(1);
    assertThat(actors.policies).hasSize(2);
  }

  @Test
  void theNonePostureCreatesNoPolicyAndKeepsTheRuntimesTemplate() {
    service.create("key-1");

    assertThat(actors.created).containsExactly(NAME + " from py312-v1");
    assertThat(actors.policies).isEmpty();
  }

  @Test
  void anEndedSandboxGetsNoPolicy() {
    actors.put(actor(NAME, "uid-old", NOW, "py312-data-v2", SubstrateSandboxService.TOMBSTONE));

    assertThatThrownBy(() -> withPosture(OPENROUTER).create("key-1")).isInstanceOf(SandboxGoneException.class);
    assertThat(actors.policies).isEmpty();
  }

  private SubstrateSandboxService limited(int maxSandboxes, int maxRunning) {
    Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    return new SubstrateSandboxService(actors, sandboxd, "c8-poc", "py312-v1", Posture.NONE,
        new SandboxLimits(maxSandboxes, maxRunning), new ActorCounts(actors, Duration.ZERO, clock), Duration.ofDays(7),
        clock);
  }

  @Test
  void aNewSandboxWaitsAtTheClustersSandboxLimitAndCreatesNothing() {
    actors.put(actor("sbx-a", "u-a", NOW, "py312-v1", Map.of()));
    actors.put(actor("sbx-b", "u-b", NOW, "py312-v1", Map.of()));

    assertThatThrownBy(() -> limited(2, 0).create("key-1"))
        .isInstanceOf(SandboxLimits.LimitReachedException.class)
        .hasMessageContaining("has 2 sandboxes, its limit is 2");
    assertThat(actors.created).isEmpty();
  }

  @Test
  void anExistingSandboxIsReusedAtTheLimit() {
    String handle = service.create("key-1").handle();
    actors.put(actor("sbx-a", "u-a", NOW, "py312-v1", Map.of()));

    assertThat(limited(2, 0).create("key-1").handle()).isEqualTo(handle);
  }

  @Test
  void endedSandboxesDoNotCount() {
    actors.put(actor("sbx-tomb", "u-t", NOW, "py312-v1", SubstrateSandboxService.TOMBSTONE));
    actors.put(actor("sbx-old", "u-o", NOW.minus(Duration.ofDays(8)), "py312-v1", Map.of()));

    assertThat(limited(1, 0).create("key-1").handle()).startsWith("c8-poc/" + NAME);
  }

  @Test
  void aSuspendedSandboxWaitsAtTheRunningLimitAndARunningOneIsUsed() {
    String handle = service.create("key-1").handle();
    actors.put(actor("sbx-busy", "u-b", NOW, "py312-v1", Map.of()));
    actors.setRunning("sbx-busy", true);

    assertThatThrownBy(() -> limited(0, 1).open(handle))
        .isInstanceOf(SandboxLimits.LimitReachedException.class)
        .hasMessageContaining("runs 1 sandboxes, its limit is 1");

    actors.setRunning(NAME, true);
    assertThat(limited(0, 1).open(handle).handle()).isEqualTo(handle);
  }

  @Test
  void withoutLimitsNothingIsListed() {
    service.create("key-1");

    assertThat(actors.lists).isZero();
  }

  private static ActorRecord actor(String name, String uid, Instant created, String template, Map<String, String> sel) {
    return new ActorRecord(name, uid, created, template, sel, false);
  }

  private static final class FakeActors implements ActorApi {
    final Map<String, ActorRecord> byName = new HashMap<>();
    final List<String> created = new ArrayList<>();
    final List<String> suspended = new ArrayList<>();
    final List<String> policies = new ArrayList<>();
    int selectorUpdates;
    int lists;
    boolean vanishOnNextGet;
    private int uids;

    void put(ActorRecord actor) {
      byName.put(actor.name(), actor);
    }

    void setRunning(String name, boolean running) {
      ActorRecord a = byName.get(name);
      put(new ActorRecord(a.name(), a.uid(), a.createTime(), a.template(), a.workerSelector(), running));
    }

    @Override
    public List<ActorRecord> list() {
      lists++;
      return List.copyOf(byName.values());
    }

    @Override
    public Optional<ActorRecord> get(String name) {
      if (vanishOnNextGet) {
        vanishOnNextGet = false;
        byName.remove(name);
      }
      return Optional.ofNullable(byName.get(name));
    }

    @Override
    public ActorRecord create(String name, String template) {
      if (byName.containsKey(name)) {
        throw new ActorExistsException(name);
      }
      created.add(name + " from " + template);
      ActorRecord actor = actor(name, "uid-" + (++uids), NOW, template, Map.of());
      put(actor);
      return actor;
    }

    @Override
    public void setWorkerSelector(String name, String uid, Map<String, String> matchLabels) {
      ActorRecord a = byName.get(name);
      if (a == null || !a.uid().equals(uid)) {
        return;
      }
      selectorUpdates++;
      put(new ActorRecord(a.name(), a.uid(), a.createTime(), a.template(), Map.copyOf(matchLabels), a.running()));
    }

    @Override
    public void suspend(String name) {
      suspended.add(name);
    }

    @Override
    public void createEgressPolicy(String name, List<Posture.Rule> rules) {
      policies.add(name + " " + rules.stream().map(r -> r.hosts() + (r.injectsKey() ? " key" : "")).toList());
    }
  }

  private static final class RecordingSandboxd implements SandboxdClient {
    final List<String> calls = new ArrayList<>();

    @Override
    public void write(String actor, String path, byte[] content) {
      calls.add("write " + actor + " " + path);
    }

    @Override
    public CommandOutcome exec(String actor, String command, long timeoutSeconds) {
      calls.add("exec " + actor + " " + command + " " + timeoutSeconds);
      return new CommandOutcome(0, "", false, false);
    }

    @Override
    public FileStat stat(String actor, String path) {
      calls.add("stat " + actor + " " + path);
      return new FileStat.Missing();
    }

    @Override
    public ReadOutcome read(String actor, String path) {
      calls.add("read " + actor + " " + path);
      return new ReadOutcome.Missing();
    }
  }
}
