package io.camunda.connector.sandbox.substrate.adapter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A named network posture (SPEC.md section 7.2): the hosts a sandbox may reach and, per host, a key the egress gateway
 * puts into a header on the way out (docs/demo/sandbox-secrets.md). Defined only in central configuration; the element
 * names one. {@link #NONE} has no rules: no network.
 *
 * @param name the posture's name, as the element references it
 * @param template the ActorTemplate for this posture's sandboxes, or null for the runtime's template. A rule with a key
 *     needs a template that mounts the gateway's trust bundle
 * @param rules what the sandbox may reach; empty means nothing
 */
public record Posture(String name, String template, List<Rule> rules) {

  public static final Posture NONE = new Posture("none", null, List.of());

  private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

  public Posture {
    Objects.requireNonNull(name, "name");
    rules = rules == null ? List.of() : List.copyOf(rules);
    if (template != null && template.isBlank()) {
      template = null;
    }
  }

  /**
   * TLS to these hosts. Without a key the gateway checks the destination and passes TLS through. With a header and a
   * key it terminates TLS, replaces the header with the prefix and the key, and sends the request on; the sandbox sends
   * any placeholder and needs a template that trusts the gateway's CA.
   *
   * @param hosts host names, for example {@code api.github.com}
   * @param ports ports, or empty for 443
   * @param header the header the key goes into, or null for no key
   * @param prefix put before the key, for example {@code "Bearer "}
   * @param credential where the key is, an {@code ate-secret://} URI, never the key itself
   */
  public record Rule(List<String> hosts, List<Integer> ports, String header, String prefix, String credential) {
    public Rule {
      hosts = hosts == null ? List.of() : List.copyOf(hosts);
      ports = ports == null ? List.of() : List.copyOf(ports);
      if (hosts.isEmpty() || hosts.stream().anyMatch(h -> h == null || h.isBlank())) {
        throw new IllegalArgumentException("a posture rule needs at least one host");
      }
      if ((header == null) != (credential == null)) {
        throw new IllegalArgumentException("a posture rule needs both a header and a credential, or neither");
      }
      if (credential != null && !credential.startsWith("ate-secret://")) {
        throw new IllegalArgumentException("a posture rule's credential is an ate-secret:// URI, not a value");
      }
      if (prefix == null) {
        prefix = "";
      }
    }

    public boolean injectsKey() {
      return credential != null;
    }
  }

  /** The template sandboxes of this posture use. */
  public String templateOr(String runtimeTemplate) {
    return template == null ? runtimeTemplate : template;
  }

  /**
   * Reads postures from JSON: an object from name to {@code {template, rules: [{hosts, ports, header, prefix,
   * credential}]}}. {@code none} is always defined and cannot be redefined.
   */
  public static Map<String, Posture> parse(String json) {
    Map<String, Posture> postures = new LinkedHashMap<>();
    postures.put(NONE.name(), NONE);
    if (json == null || json.isBlank()) {
      return Map.copyOf(postures);
    }
    Map<String, Definition> defined;
    try {
      defined = JSON.readValue(json, new TypeReference<>() {});
    } catch (JsonProcessingException e) {
      // The message names the field, never a value, so it does not show a misplaced secret.
      throw new IllegalArgumentException("the postures are not valid JSON of the expected shape: "
          + e.getOriginalMessage().replaceAll("\"[^\"]*\"", "\"…\""));
    }
    defined.forEach((name, d) -> {
      if (NONE.name().equals(name)) {
        throw new IllegalArgumentException("the posture none is built in and has no rules");
      }
      postures.put(name, new Posture(name, d.template(), d.rules()));
    });
    return Map.copyOf(postures);
  }

  private record Definition(String template, List<Rule> rules) {}
}
