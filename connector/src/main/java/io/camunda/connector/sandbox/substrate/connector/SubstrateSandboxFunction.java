package io.camunda.connector.sandbox.substrate.connector;

import io.camunda.connector.api.annotation.OutboundConnector;
import io.camunda.connector.api.error.ConnectorRetryException;
import io.camunda.connector.api.outbound.OutboundConnectorContext;
import io.camunda.connector.api.outbound.OutboundConnectorFunction;
import io.camunda.connector.sandbox.substrate.adapter.ActorCounts;
import io.camunda.connector.sandbox.substrate.adapter.Posture;
import io.camunda.connector.sandbox.substrate.adapter.SandboxLimits;
import io.camunda.connector.sandbox.substrate.adapter.SubstrateSettings;
import io.camunda.connector.sandbox.substrate.adapter.SubstrateUnavailableException;
import io.camunda.connector.sandbox.substrate.protocol.SandboxCalls;
import io.camunda.connector.sandbox.substrate.protocol.SandboxService;
import io.camunda.connector.sandbox.substrate.protocol.ToolCallResult;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The Substrate sandbox connector (SPEC.md section 6). Returns the protocol result as the job result.
 *
 * <p>A transient Substrate failure is a {@link ConnectorRetryException} with a backoff, so the job retries; any other
 * failure that no protocol code names fails the job, and an incident shows its cause when retries run out. Messages
 * name operations and handles only, never commands, output or file content.
 */
@OutboundConnector(
    name = "Substrate Sandbox",
    inputVariables = {"data"},
    type = SubstrateSandboxFunction.TYPE)
public class SubstrateSandboxFunction implements OutboundConnectorFunction {

  public static final String TYPE = "io.camunda:agenticai-sandbox-substrate:1";
  static final Duration RETRY_BACKOFF = Duration.ofSeconds(10);
  /** Long enough for the controller to suspend idle sandboxes (docs/demo/tenancy-and-limits.md). */
  static final Duration LIMIT_BACKOFF = Duration.ofSeconds(60);
  private static final Set<Status.Code> TRANSIENT = Set.of(
      Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED, Status.Code.RESOURCE_EXHAUSTED, Status.Code.ABORTED);

  private final Function<String, SandboxService> sandboxes;
  private final byte[] nameSecret;

  /**
   * Used by the connector runtime: configuration comes from the environment; the clients are created on first use and
   * shared by every posture's sandboxes.
   */
  public SubstrateSandboxFunction() {
    this(new PerPosture(System.getenv()), SubstrateEnvironment.nameSecret(System.getenv()));
  }

  /** One sandbox service whatever the posture, for tests: any posture but {@code none} is unknown. */
  SubstrateSandboxFunction(Supplier<SandboxService> sandboxes) {
    this(posture -> {
      if (!"none".equals(posture)) {
        throw unknownPosture(posture, Set.of("none"));
      }
      return sandboxes.get();
    }, null);
  }

  /** @param nameSecret the slot's secret for sandbox names, or {@code null} (see {@link InstanceSandboxes}) */
  SubstrateSandboxFunction(Function<String, SandboxService> sandboxes, byte[] nameSecret) {
    this.sandboxes = Objects.requireNonNull(sandboxes);
    this.nameSecret = nameSecret;
  }

  @Override
  public Object execute(OutboundConnectorContext context) {
    SandboxRequest request = context.bindVariables(SandboxRequest.class);
    ToolCallResult result;
    try {
      long processInstanceKey = context.getJobContext().getProcessInstanceKey();
      // Request keys name sandboxes within this process instance only.
      SandboxCalls calls = new SandboxCalls(
          new InstanceSandboxes(sandboxes.apply(request.posture()), processInstanceKey, nameSecret),
          new CamundaDocumentStore(context, processInstanceKey));
      result = calls.handle(request.toToolCall());
    } catch (SandboxLimits.LimitReachedException e) {
      throw ConnectorRetryException.builder()
          .errorCode("SANDBOX_LIMIT")
          .message("Sandbox limit reached, waiting: " + e.getMessage())
          .backoffDuration(LIMIT_BACKOFF)
          .cause(e)
          .build();
    } catch (SubstrateUnavailableException e) {
      throw retry(e.getMessage(), e);
    } catch (StatusRuntimeException e) {
      if (TRANSIENT.contains(e.getStatus().getCode())) {
        throw retry("ate-api " + e.getStatus().getCode(), e);
      }
      throw e;
    }
    return ResultView.of(result);
  }

  private static ConnectorRetryException retry(String message, Throwable cause) {
    return ConnectorRetryException.builder()
        .errorCode("SUBSTRATE_UNAVAILABLE")
        .message("Substrate is not available: " + message)
        .backoffDuration(RETRY_BACKOFF)
        .cause(cause)
        .build();
  }

  static IllegalArgumentException unknownPosture(String posture, Set<String> defined) {
    return new IllegalArgumentException(
        "unknown posture " + posture + "; this connector runtime defines " + String.join(", ", new TreeSet<>(defined)));
  }

  /**
   * The runtime's sandbox services, one per posture, created on first use. The configuration and the clients are
   * created once; a failed creation is tried again on the next call.
   */
  private static final class PerPosture implements Function<String, SandboxService> {
    private final Map<String, String> env;
    private final Map<String, SandboxService> services = new ConcurrentHashMap<>();
    private volatile Clients clients;

    PerPosture(Map<String, String> env) {
      this.env = env;
    }

    @Override
    public SandboxService apply(String posture) {
      Clients c = clients();
      Posture p = c.postures().get(posture);
      if (p == null) {
        throw unknownPosture(posture, c.postures().keySet());
      }
      return services.computeIfAbsent(posture,
          name -> c.settings().sandboxService(c.channel(), c.router(), p, c.limits(), c.counts()));
    }

    private Clients clients() {
      Clients current = clients;
      if (current == null) {
        synchronized (this) {
          if (clients == null) {
            SubstrateSettings settings = SubstrateEnvironment.settings(env);
            Map<String, Posture> postures = SubstrateEnvironment.postures(env);
            SandboxLimits limits = SubstrateEnvironment.limits(env);
            // The channel and the HTTP client live as long as the runtime; the actor counts are shared by every posture.
            ManagedChannel channel = settings.openApiChannel();
            clients = new Clients(settings, postures, limits, settings.actorCounts(channel), channel,
                settings.routerHttpClient());
          }
          current = clients;
        }
      }
      return current;
    }
  }

  private record Clients(SubstrateSettings settings, Map<String, Posture> postures, SandboxLimits limits,
      ActorCounts counts, ManagedChannel channel, HttpClient router) {}
}
