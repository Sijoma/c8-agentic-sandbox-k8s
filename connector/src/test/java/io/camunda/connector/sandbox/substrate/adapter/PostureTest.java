package io.camunda.connector.sandbox.substrate.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PostureTest {

  @Test
  void parsesNamedPosturesAndAlwaysDefinesNone() {
    Map<String, Posture> postures = Posture.parse("""
        {"openrouter": {"template": "py312-data-v2", "rules": [
           {"hosts": ["eu.openrouter.ai"], "header": "Authorization", "prefix": "Bearer ",
            "credential": "ate-secret://k8s.io/default/c8-sandbox-credentials/openrouter/api-key"}]},
         "pypi": {"rules": [{"hosts": ["pypi.org", "files.pythonhosted.org"]}]}}
        """);

    assertThat(postures).containsOnlyKeys("none", "openrouter", "pypi");
    assertThat(postures.get("none").rules()).isEmpty();
    Posture openrouter = postures.get("openrouter");
    assertThat(openrouter.templateOr("py312-v1")).isEqualTo("py312-data-v2");
    assertThat(openrouter.rules()).singleElement().satisfies(r -> {
      assertThat(r.hosts()).containsExactly("eu.openrouter.ai");
      assertThat(r.injectsKey()).isTrue();
      assertThat(r.prefix()).isEqualTo("Bearer ");
    });
    Posture pypi = postures.get("pypi");
    assertThat(pypi.templateOr("py312-v1")).isEqualTo("py312-v1");
    assertThat(pypi.rules()).singleElement().satisfies(r -> {
      assertThat(r.injectsKey()).isFalse();
      assertThat(r.prefix()).isEmpty();
      assertThat(r.ports()).isEmpty();
    });
  }

  @Test
  void noConfigurationMeansOnlyNone() {
    assertThat(Posture.parse(null)).containsOnlyKeys("none");
    assertThat(Posture.parse("  ")).containsOnlyKeys("none");
  }

  @Test
  void rejectsAKeyWithoutAHeaderAndAHeaderWithoutAKey() {
    assertThatThrownBy(() -> new Posture.Rule(List.of("a.example"), null, "Authorization", null, null))
        .hasMessageContaining("both a header and a credential");
    assertThatThrownBy(() -> new Posture.Rule(List.of("a.example"), null, null, null, "ate-secret://k8s.io/x/y"))
        .hasMessageContaining("both a header and a credential");
  }

  @Test
  void rejectsAKeyValueWhereAnAteSecretUriBelongs() {
    assertThatThrownBy(() -> new Posture.Rule(List.of("a.example"), null, "Authorization", "Bearer ", "sk-live-123"))
        .hasMessageContaining("ate-secret:// URI, not a value");
  }

  @Test
  void rejectsARuleWithoutHosts() {
    assertThatThrownBy(() -> new Posture.Rule(List.of(), null, null, null, null)).hasMessageContaining("host");
  }

  @Test
  void noneCannotBeRedefined() {
    assertThatThrownBy(() -> Posture.parse("{\"none\": {\"rules\": [{\"hosts\": [\"a.example\"]}]}}"))
        .hasMessageContaining("built in");
  }

  @Test
  void aMalformedConfigurationNamesTheProblemButNoValue() {
    assertThatThrownBy(() -> Posture.parse("{\"x\": {\"rules\": [{\"hosts\": [\"a\"], \"secret\": \"sk-live-123\"}]}}"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining("sk-live-123");
  }
}
