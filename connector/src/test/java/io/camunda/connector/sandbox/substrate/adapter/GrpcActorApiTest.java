package io.camunda.connector.sandbox.substrate.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.Timestamp;
import io.camunda.connector.sandbox.substrate.adapter.ActorApi.ActorExistsException;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import substrate.ateapi.v1.Ateapi;
import substrate.ateapi.v1.ControlGrpc;

class GrpcActorApiTest {

  @TempDir Path dir;

  private final FakeControl control = new FakeControl();
  private final List<String> authorizations = new ArrayList<>();
  private Server server;
  private ManagedChannel channel;
  private Path tokenFile;
  private GrpcActorApi api;

  @BeforeEach
  void start() throws IOException {
    String name = InProcessServerBuilder.generateName();
    ServerInterceptor captureAuth = new ServerInterceptor() {
      @Override
      public <Q, R> ServerCall.Listener<Q> interceptCall(
          ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
        authorizations.add(headers.get(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)));
        return next.startCall(call, headers);
      }
    };
    server = InProcessServerBuilder.forName(name).directExecutor()
        .addService(ServerInterceptors.intercept(control, captureAuth)).build().start();
    channel = InProcessChannelBuilder.forName(name).directExecutor().build();
    tokenFile = dir.resolve("token");
    Files.writeString(tokenFile, "token-1\n");
    api = new GrpcActorApi(channel, GrpcActorApi.bearerTokenFile(tokenFile), "c8-poc");
  }

  @AfterEach
  void stop() {
    channel.shutdownNow();
    server.shutdownNow();
  }

  @Test
  void createSendsTheAtespaceNameAndTemplateAndReadsTheRecord() {
    var created = api.create("sbx-1", "py312-v1");

    Ateapi.Actor sent = control.lastCreate;
    assertThat(sent.getMetadata().getAtespace()).isEqualTo("c8-poc");
    assertThat(sent.getMetadata().getName()).isEqualTo("sbx-1");
    assertThat(sent.getActorTemplate().getAtespace()).isEqualTo("c8-poc");
    assertThat(sent.getActorTemplate().getName()).isEqualTo("py312-v1");
    assertThat(created.uid()).isEqualTo("uid-sbx-1");
    assertThat(created.template()).isEqualTo("py312-v1");
    assertThat(created.createTime()).isEqualTo(Instant.parse("2026-12-13T12:00:00.5Z"));
    assertThat(created.running()).isFalse();
  }

  @Test
  void createOfAnExistingNameThrowsActorExists() {
    api.create("sbx-1", "py312-v1");

    assertThatThrownBy(() -> api.create("sbx-1", "py312-v1")).isInstanceOf(ActorExistsException.class);
  }

  @Test
  void getOfAMissingActorIsEmptyAndOtherErrorsPropagate() {
    assertThat(api.get("missing")).isEmpty();

    control.failNext.add(Status.UNAVAILABLE);
    assertThatThrownBy(() -> api.get("x"))
        .isInstanceOfSatisfying(StatusRuntimeException.class,
            e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
  }

  @Test
  void everyCallSendsTheCurrentBearerToken() throws IOException {
    api.get("a");
    Files.writeString(tokenFile, "token-2");
    api.get("a");

    assertThat(authorizations).containsExactly("Bearer token-1", "Bearer token-2");
  }

  @Test
  void setWorkerSelectorSendsTheReadVersionAndRetriesOnAConflict() {
    api.create("sbx-1", "py312-v1");
    control.failNextUpdate.add(Status.ABORTED);

    api.setWorkerSelector("sbx-1", "uid-sbx-1", Map.of("camunda.io/tombstone", "true"));

    assertThat(control.updates).hasSize(2);
    Ateapi.Actor last = control.updates.getLast();
    assertThat(last.getMetadata().getVersion()).isEqualTo(1);
    assertThat(last.getWorkerSelector().getMatchLabelsMap()).containsEntry("camunda.io/tombstone", "true");
    assertThat(last.getActorTemplate().getName()).isEqualTo("py312-v1");
    assertThat(last.hasStatus()).isFalse();
    assertThat(api.get("sbx-1").orElseThrow().workerSelector()).containsEntry("camunda.io/tombstone", "true");
  }

  @Test
  void setWorkerSelectorLeavesAnActorWithAnotherUidAlone() {
    api.create("sbx-1", "py312-v1");

    api.setWorkerSelector("sbx-1", "uid-other", Map.of("camunda.io/tombstone", "true"));
    api.setWorkerSelector("missing", "uid", Map.of("camunda.io/tombstone", "true"));

    assertThat(control.updates).isEmpty();
  }

  @Test
  void setWorkerSelectorGivesUpAfterThreeConflicts() {
    api.create("sbx-1", "py312-v1");
    for (int i = 0; i < 3; i++) {
      control.failNextUpdate.add(Status.ABORTED);
    }

    assertThatThrownBy(() -> api.setWorkerSelector("sbx-1", "uid-sbx-1", Map.of("k", "v")))
        .isInstanceOf(StatusRuntimeException.class);
  }

  @Test
  void suspendIsSynchronousAndIgnoresAMissingActor() {
    api.suspend("sbx-1");
    control.failNext.add(Status.NOT_FOUND);
    api.suspend("gone");

    assertThat(control.suspends).hasSize(2);
    assertThat(control.suspends.getFirst().getOptions().getMode())
        .isEqualTo(Ateapi.DurabilityMode.DURABILITY_MODE_SYNCHRONOUS);
  }

  @Test
  void createEgressPolicySendsHttpsRulesWithTheKeysUriNotAValue() {
    api.createEgressPolicy("sbx-1", List.of(
        new Posture.Rule(List.of("eu.openrouter.ai"), List.of(), "Authorization", "Bearer ",
            "ate-secret://k8s.io/default/c8-sandbox-credentials/openrouter/api-key"),
        new Posture.Rule(List.of("pypi.org", "files.pythonhosted.org"), List.of(443, 8443), null, null, null)));

    Ateapi.CreateActorEgressPolicyRequest sent = control.policies.getFirst();
    assertThat(sent.getActor().getAtespace()).isEqualTo("c8-poc");
    assertThat(sent.getActor().getName()).isEqualTo("sbx-1");
    assertThat(sent.getEgressPolicy().getMetadata().getName()).isEqualTo("default");
    Ateapi.HttpsRule withKey = sent.getEgressPolicy().getRules(0).getHttps();
    assertThat(withKey.getHostnamesList()).containsExactly("eu.openrouter.ai");
    assertThat(withKey.hasPorts()).isFalse();
    Ateapi.CredentialHeader header = withKey.getEffects().getReplaceHeaders(0);
    assertThat(header.getHeader()).isEqualTo("Authorization");
    assertThat(header.getPrefix()).isEqualTo("Bearer ");
    assertThat(header.getCredentialUri()).isEqualTo("ate-secret://k8s.io/default/c8-sandbox-credentials/openrouter/api-key");
    // Without a key: TLS passes through, so the sandbox needs no trust in the gateway's CA.
    assertThat(sent.getEgressPolicy().getRules(1).hasHttps()).isFalse();
    Ateapi.TlsPassthroughRule plain = sent.getEgressPolicy().getRules(1).getTlsPassthrough();
    assertThat(plain.getHostnamesList()).containsExactly("pypi.org", "files.pythonhosted.org");
    assertThat(plain.getPorts().getNumbersList()).containsExactly(443, 8443);
  }

  // Substrate requires the ports of a passthrough rule (it defaults only those of an HTTPS rule), so a rule without
  // ports, which the posture documents as port 443, must name 443 itself.
  @Test
  void createEgressPolicySendsPort443ForAPassthroughRuleWithoutPorts() {
    api.createEgressPolicy("sbx-1", List.of(
        new Posture.Rule(List.of("github.com", "api.github.com"), List.of(), null, null, null),
        new Posture.Rule(List.of("pypi.org"), null, null, null, null)));

    Ateapi.EgressPolicy policy = control.policies.getFirst().getEgressPolicy();
    assertThat(policy.getRules(0).getTlsPassthrough().getPorts().getNumbersList()).containsExactly(443);
    assertThat(policy.getRules(1).getTlsPassthrough().getPorts().getNumbersList()).containsExactly(443);
  }

  @Test
  void createEgressPolicyTreatsAnExistingPolicyAsCreatedAndRethrowsOtherErrors() {
    control.failNext.add(Status.ALREADY_EXISTS);
    api.createEgressPolicy("sbx-1", List.of(new Posture.Rule(List.of("pypi.org"), null, null, null, null)));

    control.failNext.add(Status.PERMISSION_DENIED);
    assertThatThrownBy(() -> api.createEgressPolicy("sbx-1",
        List.of(new Posture.Rule(List.of("pypi.org"), null, null, null, null))))
        .isInstanceOf(StatusRuntimeException.class)
        .hasMessageContaining("PERMISSION_DENIED");
  }

  @Test
  void listReadsEveryPageOfTheAtespace() {
    api.create("sbx-1", "py312-v1");
    api.create("sbx-2", "py312-v1");
    api.create("sbx-3", "py312-v1");
    control.pageSize = 2;

    assertThat(api.list()).extracting(ActorApi.ActorRecord::name).containsExactlyInAnyOrder("sbx-1", "sbx-2", "sbx-3");
    assertThat(control.listAtespaces).containsOnly("c8-poc").hasSize(2);
  }

  /** Keeps actors in memory and bumps a version on every update, as the API does. */
  private static final class FakeControl extends ControlGrpc.ControlImplBase {
    final Map<String, Ateapi.Actor> actors = new HashMap<>();
    final Deque<Status> failNext = new ArrayDeque<>();
    final Deque<Status> failNextUpdate = new ArrayDeque<>();
    final List<Ateapi.Actor> updates = new ArrayList<>();
    final List<Ateapi.SuspendActorRequest> suspends = new ArrayList<>();
    final List<Ateapi.CreateActorEgressPolicyRequest> policies = new ArrayList<>();
    final List<String> listAtespaces = new ArrayList<>();
    int pageSize = 500;
    Ateapi.Actor lastCreate;

    private boolean failed(StreamObserver<?> observer) {
      Status status = failNext.poll();
      if (status != null) {
        observer.onError(status.asRuntimeException());
        return true;
      }
      return false;
    }

    @Override
    public void getActor(Ateapi.GetActorRequest request, StreamObserver<Ateapi.Actor> observer) {
      if (failed(observer)) {
        return;
      }
      Ateapi.Actor actor = actors.get(request.getActor().getName());
      if (actor == null) {
        observer.onError(Status.NOT_FOUND.asRuntimeException());
        return;
      }
      observer.onNext(actor);
      observer.onCompleted();
    }

    @Override
    public void listActors(Ateapi.ListActorsRequest request, StreamObserver<Ateapi.ListActorsResponse> observer) {
      listAtespaces.add(request.getAtespace());
      List<Ateapi.Actor> all = actors.values().stream()
          .sorted(java.util.Comparator.comparing(a -> a.getMetadata().getName())).toList();
      int from = request.getOptions().getPageToken().isEmpty() ? 0 : Integer.parseInt(request.getOptions().getPageToken());
      int to = Math.min(all.size(), from + pageSize);
      observer.onNext(Ateapi.ListActorsResponse.newBuilder().addAllActors(all.subList(from, to))
          .setNextPageToken(to < all.size() ? String.valueOf(to) : "").build());
      observer.onCompleted();
    }

    @Override
    public void createActorEgressPolicy(
        Ateapi.CreateActorEgressPolicyRequest request, StreamObserver<Ateapi.EgressPolicy> observer) {
      if (failed(observer)) {
        return;
      }
      policies.add(request);
      observer.onNext(request.getEgressPolicy());
      observer.onCompleted();
    }

    @Override
    public void createActor(Ateapi.CreateActorRequest request, StreamObserver<Ateapi.Actor> observer) {
      lastCreate = request.getActor();
      String name = request.getActor().getMetadata().getName();
      if (actors.containsKey(name)) {
        observer.onError(Status.ALREADY_EXISTS.asRuntimeException());
        return;
      }
      Ateapi.Actor actor = request.getActor().toBuilder()
          .setMetadata(request.getActor().getMetadata().toBuilder()
              .setUid("uid-" + name).setVersion(1)
              .setCreateTime(Timestamp.newBuilder().setSeconds(Instant.parse("2026-12-13T12:00:00Z").getEpochSecond())
                  .setNanos(500_000_000)))
          .setStatus(Ateapi.ActorStatus.newBuilder().setState(Ateapi.ActorState.ACTOR_STATE_SUSPENDED))
          .build();
      actors.put(name, actor);
      observer.onNext(actor);
      observer.onCompleted();
    }

    @Override
    public void updateActor(Ateapi.UpdateActorRequest request, StreamObserver<Ateapi.Actor> observer) {
      updates.add(request.getActor());
      Status status = failNextUpdate.poll();
      if (status != null) {
        observer.onError(status.asRuntimeException());
        return;
      }
      Ateapi.Actor current = actors.get(request.getActor().getMetadata().getName());
      if (current.getMetadata().getVersion() != request.getActor().getMetadata().getVersion()) {
        observer.onError(Status.ABORTED.asRuntimeException());
        return;
      }
      Ateapi.Actor updated = request.getActor().toBuilder()
          .setMetadata(current.getMetadata().toBuilder().setVersion(current.getMetadata().getVersion() + 1))
          .setStatus(current.getStatus())
          .build();
      actors.put(updated.getMetadata().getName(), updated);
      observer.onNext(updated);
      observer.onCompleted();
    }

    @Override
    public void suspendActor(
        Ateapi.SuspendActorRequest request, StreamObserver<Ateapi.SuspendActorResponse> observer) {
      suspends.add(request);
      if (failed(observer)) {
        return;
      }
      observer.onNext(Ateapi.SuspendActorResponse.getDefaultInstance());
      observer.onCompleted();
    }
  }
}
