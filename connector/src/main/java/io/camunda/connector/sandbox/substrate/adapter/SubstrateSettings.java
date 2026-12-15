package io.camunda.connector.sandbox.substrate.adapter;

import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContext;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslProvider;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import javax.net.ssl.SSLException;

/**
 * Central configuration of the connector's Substrate side (SPEC.md section 5.1), and the wiring from it to a
 * {@link SubstrateSandboxService}. All credentials are mounted files, read again when they rotate.
 *
 * @param apiTarget gRPC target of ate-api-server, for example {@code dns:///api.ate-system.svc:443}
 * @param apiServerName the name in the ate-api serving certificate, {@code api.ate-system.svc}
 * @param apiTokenFile a projected ServiceAccount token with the audience {@code api.ate-system.svc}
 * @param routerUri atenet-router's HTTPS endpoint, for example {@code https://atenet-router.ate-system.svc}
 * @param serviceTrustBundle trust bundle of the servicedns signer, which signs both serving certificates
 * @param routerClientCredentials key and certificate chain from the podidentity signer; its SPIFFE ID must be in the
 *     router's ingress allow-list
 * @param atespace the atespace of every sandbox of this runtime
 * @param template the ActorTemplate sandboxes are created from
 * @param lifetime how long a sandbox lives from creation
 */
public record SubstrateSettings(
    String apiTarget,
    String apiServerName,
    Path apiTokenFile,
    URI routerUri,
    Path serviceTrustBundle,
    Path routerClientCredentials,
    String atespace,
    String template,
    Duration lifetime) {

  public SubstrateSettings {
    Objects.requireNonNull(apiTarget, "apiTarget");
    Objects.requireNonNull(apiServerName, "apiServerName");
    Objects.requireNonNull(apiTokenFile, "apiTokenFile");
    Objects.requireNonNull(routerUri, "routerUri");
    Objects.requireNonNull(serviceTrustBundle, "serviceTrustBundle");
    Objects.requireNonNull(routerClientCredentials, "routerClientCredentials");
    Objects.requireNonNull(atespace, "atespace");
    Objects.requireNonNull(template, "template");
    Objects.requireNonNull(lifetime, "lifetime");
    if (lifetime.isZero() || lifetime.isNegative()) {
      throw new IllegalArgumentException("lifetime must be positive");
    }
  }

  /**
   * Opens the gRPC channel; the caller closes it with {@link ManagedChannel#shutdown()}.
   *
   * <p>Uses the JDK TLS provider: Substrate's servicedns CA signs with Ed25519, which the JDK trust manager rejects
   * when it runs under Netty's OpenSSL engine.
   */
  public ManagedChannel openApiChannel() {
    try {
      SslContext tls = GrpcSslContexts.configure(SslContextBuilder.forClient(), SslProvider.JDK)
          .trustManager(PemTls.trustManager(serviceTrustBundle))
          .build();
      return NettyChannelBuilder.forTarget(apiTarget).sslContext(tls).overrideAuthority(apiServerName).build();
    } catch (SSLException e) {
      throw new IllegalStateException("cannot build the TLS context for ate-api", e);
    }
  }

  public HttpClient routerHttpClient() {
    return HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .sslContext(PemTls.context(serviceTrustBundle, routerClientCredentials))
        .connectTimeout(Duration.ofSeconds(10))
        .build();
  }

  public SubstrateSandboxService sandboxService(ManagedChannel apiChannel, HttpClient router) {
    return sandboxService(apiChannel, router, Posture.NONE);
  }

  /** Sandboxes with a network posture; the channel and the client can be shared across postures. */
  public SubstrateSandboxService sandboxService(ManagedChannel apiChannel, HttpClient router, Posture posture) {
    return sandboxService(apiChannel, router, posture, SandboxLimits.NONE, null);
  }

  /** Sandboxes with a posture and limits per Camunda cluster; share {@code counts} (see {@link #actorCounts}). */
  public SubstrateSandboxService sandboxService(ManagedChannel apiChannel, HttpClient router, Posture posture,
      SandboxLimits limits, ActorCounts counts) {
    return new SubstrateSandboxService(
        actorApi(apiChannel),
        new RouterSandboxdClient(router, routerUri, atespace),
        atespace,
        template,
        posture,
        limits,
        counts,
        lifetime,
        Clock.systemUTC());
  }

  /** The atespace's actors for the limits, listed at most every five seconds. */
  public ActorCounts actorCounts(ManagedChannel apiChannel) {
    return new ActorCounts(actorApi(apiChannel), Duration.ofSeconds(5), Clock.systemUTC());
  }

  private GrpcActorApi actorApi(ManagedChannel apiChannel) {
    return new GrpcActorApi(apiChannel, GrpcActorApi.bearerTokenFile(apiTokenFile), atespace);
  }
}
