package io.camunda.connector.sandbox.substrate.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslProvider;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import substrate.ateapi.v1.Ateapi;
import substrate.ateapi.v1.ControlGrpc;

/**
 * The ate-api channel from {@link SubstrateSettings} over real TLS, with a serving certificate from an Ed25519 CA as
 * Substrate's servicedns signer issues. Netty's default OpenSSL engine rejected this chain in the cluster.
 */
class GrpcTlsTest {

  @TempDir Path dir;
  private Server server;
  private ManagedChannel channel;
  private final List<String> authorizations = new ArrayList<>();

  @AfterEach
  void stop() {
    if (channel != null) {
      channel.shutdownNow();
    }
    if (server != null) {
      server.shutdownNow();
    }
  }

  @Test
  void callsAteApiOverTlsWithAnEd25519ServiceCaAndABearerToken() throws Exception {
    TestPki.Ca serviceCa = new TestPki.Ca("servicedns", true);
    TestPki.Issued serving = serviceCa.issue("ate-api-server", "api.ate-system.svc");
    server = startServer(serving);

    SubstrateSettings settings = settings(serviceCa);
    channel = settings.openApiChannel();
    GrpcActorApi api = new GrpcActorApi(channel, GrpcActorApi.bearerTokenFile(settings.apiTokenFile()), "c8-poc");

    assertThat(api.get("sbx-1")).isEmpty();
    assertThat(authorizations).containsExactly("Bearer projected-token");
  }

  @Test
  void refusesAServerCertificateForAnotherName() throws Exception {
    TestPki.Ca serviceCa = new TestPki.Ca("servicedns", true);
    server = startServer(serviceCa.issue("impostor", "impostor.ate-system.svc"));

    channel = settings(serviceCa).openApiChannel();
    GrpcActorApi api = new GrpcActorApi(channel,
        GrpcActorApi.bearerTokenFile(Files.writeString(dir.resolve("t"), "x")), "c8-poc");

    org.assertj.core.api.Assertions.assertThatThrownBy(() -> api.get("sbx-1"))
        .isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class,
            e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
    assertThat(authorizations).as("no request reached the server").isEmpty();
  }

  private SubstrateSettings settings(TestPki.Ca serviceCa) throws Exception {
    Path trust = Files.writeString(dir.resolve("service-ca.pem"), TestPki.pem(serviceCa.certificate));
    Path token = Files.writeString(dir.resolve("token"), "projected-token");
    return new SubstrateSettings("localhost:" + server.getPort(), "api.ate-system.svc", token,
        URI.create("https://unused"), trust, dir.resolve("unused.pem"), "c8-poc", "py312-v1", Duration.ofDays(7));
  }

  private Server startServer(TestPki.Issued serving) throws Exception {
    ServerInterceptor captureAuth = new ServerInterceptor() {
      @Override
      public <Q, R> ServerCall.Listener<Q> interceptCall(
          ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
        authorizations.add(headers.get(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)));
        return next.startCall(call, headers);
      }
    };
    ControlGrpc.ControlImplBase control = new ControlGrpc.ControlImplBase() {
      @Override
      public void getActor(Ateapi.GetActorRequest request, StreamObserver<Ateapi.Actor> observer) {
        observer.onError(Status.NOT_FOUND.asRuntimeException());
      }
    };
    var tls = GrpcSslContexts.configure(
            SslContextBuilder.forServer(serving.keys().getPrivate(), serving.certificate()), SslProvider.JDK)
        .build();
    return NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
        .sslContext(tls)
        .addService(ServerInterceptors.intercept(control, captureAuth))
        .build()
        .start();
  }
}
