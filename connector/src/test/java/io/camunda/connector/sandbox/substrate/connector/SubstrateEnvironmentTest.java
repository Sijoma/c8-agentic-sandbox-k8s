package io.camunda.connector.sandbox.substrate.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import io.camunda.connector.sandbox.substrate.adapter.SandboxLimits;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SubstrateEnvironmentTest {

  @Test
  void theNameSecretIsOptionalButNotShort() {
    assertThat(SubstrateEnvironment.nameSecret(Map.of())).isNull();
    assertThat(SubstrateEnvironment.nameSecret(Map.of("CAMUNDA_CONNECTOR_SUBSTRATE_NAME_SECRET", " ")))
        .isNull();
    assertThat(SubstrateEnvironment.nameSecret(Map.of(
        "CAMUNDA_CONNECTOR_SUBSTRATE_NAME_SECRET", "x".repeat(32)))).hasSize(32);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> SubstrateEnvironment.nameSecret(Map.of(
        "CAMUNDA_CONNECTOR_SUBSTRATE_NAME_SECRET", "too-short")))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("at least 32 characters");
  }

  @Test
  void defaultsFitARuntimeInTheSubstrateCluster() {
    var settings = SubstrateEnvironment.settings(Map.of(
        "CAMUNDA_CONNECTOR_SUBSTRATE_ATESPACE", "c8-poc",
        "CAMUNDA_CONNECTOR_SUBSTRATE_TEMPLATE", "py312-v1"));

    assertThat(settings.apiTarget()).isEqualTo("dns:///api.ate-system.svc:443");
    assertThat(settings.apiServerName()).isEqualTo("api.ate-system.svc");
    assertThat(settings.routerUri()).isEqualTo(URI.create("https://atenet-router.ate-system.svc"));
    assertThat(settings.apiTokenFile()).isEqualTo(Path.of("/run/substrate/api/token"));
    assertThat(settings.lifetime()).isEqualTo(Duration.ofDays(7));
  }

  @Test
  void everySettingCanBeOverridden() {
    var settings = SubstrateEnvironment.settings(Map.of(
        "CAMUNDA_CONNECTOR_SUBSTRATE_ATESPACE", "tenant-a",
        "CAMUNDA_CONNECTOR_SUBSTRATE_TEMPLATE", "py312-v2",
        "CAMUNDA_CONNECTOR_SUBSTRATE_API_ADDRESS", "dns:///api.other:443",
        "CAMUNDA_CONNECTOR_SUBSTRATE_ROUTER_ADDRESS", "https://router.other",
        "CAMUNDA_CONNECTOR_SUBSTRATE_LIFETIME", "PT8H"));

    assertThat(settings.atespace()).isEqualTo("tenant-a");
    assertThat(settings.apiTarget()).isEqualTo("dns:///api.other:443");
    assertThat(settings.routerUri()).isEqualTo(URI.create("https://router.other"));
    assertThat(settings.lifetime()).isEqualTo(Duration.ofHours(8));
  }

  @Test
  void atespaceAndTemplateAreRequired() {
    assertThatThrownBy(() -> SubstrateEnvironment.settings(Map.of("CAMUNDA_CONNECTOR_SUBSTRATE_TEMPLATE", " ")))
        .hasMessageContaining("CAMUNDA_CONNECTOR_SUBSTRATE_ATESPACE")
        .hasMessageContaining("CAMUNDA_CONNECTOR_SUBSTRATE_TEMPLATE");
  }

  @Test
  void posturesComeFromJsonAndNoneIsAlwaysThere() {
    assertThat(SubstrateEnvironment.postures(Map.of())).containsOnlyKeys("none");
    assertThat(SubstrateEnvironment.postures(Map.of("CAMUNDA_CONNECTOR_SUBSTRATE_POSTURES",
        "{\"pypi\": {\"rules\": [{\"hosts\": [\"pypi.org\"]}]}}"))).containsOnlyKeys("none", "pypi");
  }

  @Test
  void limitsPerClusterAreOptionalWholeNumbers() {
    assertThat(SubstrateEnvironment.limits(Map.of())).isEqualTo(new SandboxLimits(0, 0));
    assertThat(SubstrateEnvironment.limits(Map.of("CAMUNDA_CONNECTOR_SUBSTRATE_MAX_SANDBOXES", "100",
        "CAMUNDA_CONNECTOR_SUBSTRATE_MAX_RUNNING", " 10 "))).isEqualTo(new SandboxLimits(100, 10));
    assertThatThrownBy(() -> SubstrateEnvironment.limits(Map.of("CAMUNDA_CONNECTOR_SUBSTRATE_MAX_RUNNING", "ten")))
        .hasMessageContaining("whole number");
    assertThatThrownBy(() -> SubstrateEnvironment.limits(Map.of("CAMUNDA_CONNECTOR_SUBSTRATE_MAX_RUNNING", "-1")))
        .hasMessageContaining("zero (none) or positive");
  }
}
