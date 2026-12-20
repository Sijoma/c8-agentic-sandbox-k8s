package io.camunda.connector.sandbox.substrate.connector;

import io.camunda.connector.sandbox.substrate.adapter.Posture;
import io.camunda.connector.sandbox.substrate.adapter.SandboxLimits;
import io.camunda.connector.sandbox.substrate.adapter.SubstrateSettings;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Central configuration from the connector runtime's environment (SPEC.md section 5.1), with Spring's relaxed names:
 * {@code camunda.connector.substrate.api.address} is {@code CAMUNDA_CONNECTOR_SUBSTRATE_API_ADDRESS}. Defaults fit a
 * runtime in the Substrate cluster with the volumes of {@code deploy/kind/conformance.yaml}.
 */
final class SubstrateEnvironment {

  static final String PREFIX = "CAMUNDA_CONNECTOR_SUBSTRATE_";

  private SubstrateEnvironment() {}

  static SubstrateSettings settings(Map<String, String> env) {
    Function<String, String> get = name -> {
      String value = env.get(PREFIX + name);
      return value == null || value.isBlank() ? null : value.strip();
    };
    List<String> missing = new ArrayList<>();
    String atespace = get.apply("ATESPACE");
    String template = get.apply("TEMPLATE");
    if (atespace == null) {
      missing.add(PREFIX + "ATESPACE");
    }
    if (template == null) {
      missing.add(PREFIX + "TEMPLATE");
    }
    if (!missing.isEmpty()) {
      throw new IllegalStateException("the Substrate sandbox connector needs " + String.join(" and ", missing));
    }
    return new SubstrateSettings(
        or(get.apply("API_ADDRESS"), "dns:///api.ate-system.svc:443"),
        or(get.apply("API_SERVER_NAME"), "api.ate-system.svc"),
        Path.of(or(get.apply("API_TOKEN_FILE"), "/run/substrate/api/token")),
        URI.create(or(get.apply("ROUTER_ADDRESS"), "https://atenet-router.ate-system.svc")),
        Path.of(or(get.apply("TLS_SERVICE_TRUST_BUNDLE"), "/run/substrate/router/service-ca.pem")),
        Path.of(or(get.apply("TLS_ROUTER_CLIENT_CREDENTIALS"), "/run/substrate/router/credential-bundle.pem")),
        atespace,
        template,
        Duration.parse(or(get.apply("LIFETIME"), "P7D")));
  }

  /**
   * The named network postures, from {@code CAMUNDA_CONNECTOR_SUBSTRATE_POSTURES} as JSON (see {@link Posture#parse});
   * {@code none} only, if unset.
   */
  static Map<String, Posture> postures(Map<String, String> env) {
    return Posture.parse(env.get(PREFIX + "POSTURES"));
  }

  /**
   * The limits per Camunda cluster: {@code CAMUNDA_CONNECTOR_SUBSTRATE_MAX_SANDBOXES} and {@code ..._MAX_RUNNING}, whole
   * numbers; unset or 0 means no limit.
   */
  static SandboxLimits limits(Map<String, String> env) {
    return new SandboxLimits(count(env, "MAX_SANDBOXES"), count(env, "MAX_RUNNING"));
  }

  /**
   * The secret sandbox names are derived with, from {@code CAMUNDA_CONNECTOR_SUBSTRATE_NAME_SECRET}, or {@code null} if
   * unset: names then come from the process instance and request key alone, which anyone can compute.
   */
  static byte[] nameSecret(Map<String, String> env) {
    String value = env.get(PREFIX + "NAME_SECRET");
    if (value == null || value.isBlank()) {
      return null;
    }
    if (value.strip().length() < 32) {
      throw new IllegalStateException(PREFIX + "NAME_SECRET must have at least 32 characters");
    }
    return value.strip().getBytes(StandardCharsets.UTF_8);
  }

  private static int count(Map<String, String> env, String name) {
    String value = env.get(PREFIX + name);
    if (value == null || value.isBlank()) {
      return 0;
    }
    try {
      return Integer.parseInt(value.strip());
    } catch (NumberFormatException e) {
      throw new IllegalStateException(PREFIX + name + " must be a whole number");
    }
  }

  private static String or(String value, String fallback) {
    return value == null ? fallback : value;
  }
}
