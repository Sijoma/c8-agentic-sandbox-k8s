package io.camunda.connector.sandbox.substrate.adapter;

import com.google.protobuf.Timestamp;
import io.grpc.CallCredentials;
import io.grpc.Channel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import substrate.ateapi.v1.Ateapi;
import substrate.ateapi.v1.ControlGrpc;

/** {@link ActorApi} over the ate-api {@code Control} gRPC service, in one atespace. */
public final class GrpcActorApi implements ActorApi {

  private static final Duration CALL_TIMEOUT = Duration.ofSeconds(30);
  // A synchronous suspend waits for the snapshot upload.
  private static final Duration SUSPEND_TIMEOUT = Duration.ofMinutes(2);
  private static final int UPDATE_ATTEMPTS = 3;

  private final ControlGrpc.ControlBlockingStub stub;
  private final String atespace;

  public GrpcActorApi(Channel channel, CallCredentials credentials, String atespace) {
    this.stub = ControlGrpc.newBlockingStub(channel).withCallCredentials(credentials);
    this.atespace = Objects.requireNonNull(atespace);
  }

  /** Sends {@code authorization: Bearer <token>}, reading the token file on every call so a rotated token is used. */
  public static CallCredentials bearerTokenFile(Path tokenFile) {
    Metadata.Key<String> authorization = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    return new CallCredentials() {
      @Override
      public void applyRequestMetadata(RequestInfo info, Executor executor, MetadataApplier applier) {
        executor.execute(() -> {
          try {
            Metadata headers = new Metadata();
            headers.put(authorization, "Bearer " + Files.readString(tokenFile).strip());
            applier.apply(headers);
          } catch (IOException e) {
            applier.fail(Status.UNAUTHENTICATED.withDescription("cannot read the token file").withCause(e));
          }
        });
      }
    };
  }

  @Override
  public Optional<ActorRecord> get(String name) {
    try {
      Ateapi.Actor actor = call(CALL_TIMEOUT).getActor(Ateapi.GetActorRequest.newBuilder().setActor(ref(name)).build());
      return Optional.of(record(actor));
    } catch (StatusRuntimeException e) {
      if (e.getStatus().getCode() == Status.Code.NOT_FOUND) {
        return Optional.empty();
      }
      throw e;
    }
  }

  @Override
  public List<ActorRecord> list() {
    List<ActorRecord> all = new java.util.ArrayList<>();
    String page = "";
    do {
      Ateapi.ListActorsResponse response = call(CALL_TIMEOUT).listActors(Ateapi.ListActorsRequest.newBuilder()
          .setAtespace(atespace)
          .setOptions(Ateapi.ListOptions.newBuilder().setPageSize(500).setPageToken(page))
          .build());
      response.getActorsList().forEach(actor -> all.add(record(actor)));
      page = response.getNextPageToken();
    } while (!page.isEmpty());
    return all;
  }

  @Override
  public ActorRecord create(String name, String template) {
    Ateapi.Actor actor = Ateapi.Actor.newBuilder()
        .setMetadata(Ateapi.ResourceMetadata.newBuilder().setAtespace(atespace).setName(name))
        .setActorTemplate(ref(template))
        .build();
    try {
      return record(call(CALL_TIMEOUT).createActor(Ateapi.CreateActorRequest.newBuilder().setActor(actor).build()));
    } catch (StatusRuntimeException e) {
      if (e.getStatus().getCode() == Status.Code.ALREADY_EXISTS) {
        throw new ActorExistsException(name);
      }
      throw e;
    }
  }

  @Override
  public void setWorkerSelector(String name, String uid, Map<String, String> matchLabels) {
    for (int attempt = 1; ; attempt++) {
      Ateapi.Actor current;
      try {
        current = call(CALL_TIMEOUT).getActor(Ateapi.GetActorRequest.newBuilder().setActor(ref(name)).build());
      } catch (StatusRuntimeException e) {
        if (e.getStatus().getCode() == Status.Code.NOT_FOUND) {
          return;
        }
        throw e;
      }
      if (!current.getMetadata().getUid().equals(uid)) {
        return;
      }
      // Send the actor as read, with its version, so a concurrent change fails instead of being overwritten.
      Ateapi.Actor updated = current.toBuilder()
          .clearStatus()
          .setWorkerSelector(Ateapi.Selector.newBuilder().putAllMatchLabels(matchLabels))
          .build();
      try {
        call(CALL_TIMEOUT).updateActor(Ateapi.UpdateActorRequest.newBuilder().setActor(updated).build());
        return;
      } catch (StatusRuntimeException e) {
        Status.Code code = e.getStatus().getCode();
        if (code == Status.Code.NOT_FOUND) {
          return;
        }
        boolean conflict = code == Status.Code.ABORTED || code == Status.Code.FAILED_PRECONDITION;
        if (!conflict || attempt >= UPDATE_ATTEMPTS) {
          throw e;
        }
      }
    }
  }

  @Override
  public void suspend(String name) {
    try {
      call(SUSPEND_TIMEOUT).suspendActor(Ateapi.SuspendActorRequest.newBuilder()
          .setActor(ref(name))
          .setOptions(Ateapi.SuspendOptions.newBuilder().setMode(Ateapi.DurabilityMode.DURABILITY_MODE_SYNCHRONOUS))
          .build());
    } catch (StatusRuntimeException e) {
      if (e.getStatus().getCode() != Status.Code.NOT_FOUND) {
        throw e;
      }
    }
  }

  @Override
  public void createEgressPolicy(String name, List<Posture.Rule> rules) {
    Ateapi.EgressPolicy.Builder policy = Ateapi.EgressPolicy.newBuilder()
        .setMetadata(Ateapi.ResourceMetadata.newBuilder().setAtespace(atespace).setName("default"));
    for (Posture.Rule rule : rules) {
      Ateapi.Ports ports = Ateapi.Ports.newBuilder().addAllNumbers(rule.ports()).build();
      if (rule.injectsKey()) {
        // The gateway terminates TLS to put the key in: the sandbox must trust its CA (the template's trust bundle).
        Ateapi.HttpsRule.Builder https = Ateapi.HttpsRule.newBuilder().addAllHostnames(rule.hosts())
            .setEffects(Ateapi.HttpRuleEffects.newBuilder().addReplaceHeaders(Ateapi.CredentialHeader.newBuilder()
                .setHeader(rule.header()).setPrefix(rule.prefix()).setCredentialUri(rule.credential())));
        if (!rule.ports().isEmpty()) {
          https.setPorts(ports);
        }
        policy.addRules(Ateapi.EgressRule.newBuilder().setHttps(https));
      } else {
        // Without a key the gateway only checks the destination and passes TLS through: any template works.
        // Substrate requires a passthrough rule's ports (it defaults only an HTTPS rule's), so no ports means 443 here.
        Ateapi.TlsPassthroughRule.Builder passthrough = Ateapi.TlsPassthroughRule.newBuilder().addAllHostnames(rule.hosts())
            .setPorts(rule.ports().isEmpty() ? Ateapi.Ports.newBuilder().addNumbers(443).build() : ports);
        policy.addRules(Ateapi.EgressRule.newBuilder().setTlsPassthrough(passthrough));
      }
    }
    try {
      call(CALL_TIMEOUT).createActorEgressPolicy(Ateapi.CreateActorEgressPolicyRequest.newBuilder()
          .setActor(ref(name)).setEgressPolicy(policy).build());
    } catch (StatusRuntimeException e) {
      if (e.getStatus().getCode() != Status.Code.ALREADY_EXISTS) {
        throw e;
      }
    }
  }

  private ControlGrpc.ControlBlockingStub call(Duration timeout) {
    return stub.withDeadlineAfter(timeout.toMillis(), TimeUnit.MILLISECONDS);
  }

  private Ateapi.ObjectRef ref(String name) {
    return Ateapi.ObjectRef.newBuilder().setAtespace(atespace).setName(name).build();
  }

  private static ActorRecord record(Ateapi.Actor actor) {
    Timestamp created = actor.getMetadata().getCreateTime();
    Ateapi.ActorState state = actor.getStatus().getState();
    return new ActorRecord(
        actor.getMetadata().getName(),
        actor.getMetadata().getUid(),
        Instant.ofEpochSecond(created.getSeconds(), created.getNanos()),
        actor.getActorTemplate().getName(),
        Map.copyOf(actor.getWorkerSelector().getMatchLabelsMap()),
        state == Ateapi.ActorState.ACTOR_STATE_RUNNING || state == Ateapi.ActorState.ACTOR_STATE_RESUMING);
  }
}
