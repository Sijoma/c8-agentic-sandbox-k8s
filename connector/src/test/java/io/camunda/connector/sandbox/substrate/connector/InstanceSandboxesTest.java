package io.camunda.connector.sandbox.substrate.connector;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.connector.sandbox.substrate.protocol.FakeSandboxService;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Sandbox keys are bound to the process instance, and with a secret cannot be computed. */
class InstanceSandboxesTest {

  private static final byte[] SECRET = "a-slot-secret-of-at-least-32-characters".getBytes(StandardCharsets.UTF_8);

  private static String key(long instance, String requestKey, byte[] secret) {
    return new InstanceSandboxes(new FakeSandboxService(), instance, secret).key(requestKey);
  }

  @Test
  void theKeyIsTheInstanceAndTheRequestKey() {
    assertThat(key(4711, "key-1", null)).isEqualTo("4711/key-1");
    assertThat(key(4711, null, null)).isEqualTo("4711/").isEqualTo(key(4711, "", null));
  }

  @Test
  void noRequestKeyGivesTheKeyOfAnotherInstance() {
    // The instance key has only digits and ends at the first "/": a key cannot move that boundary.
    List<String[]> pairs = List.of(
        new String[] {"12", "3/x"}, new String[] {"123", "x"}, new String[] {"1", "23/x"},
        new String[] {"12", "3"}, new String[] {"123", ""}, new String[] {"12", "/3"});
    Set<String> keys = new HashSet<>();
    for (String[] pair : pairs) {
      keys.add(key(Long.parseLong(pair[0]), pair[1], null));
      keys.add(key(Long.parseLong(pair[0]), pair[1], SECRET));
    }
    assertThat(keys).hasSize(pairs.size() * 2);
  }

  @Test
  void withASecretTheKeyIsAStableHmacThatTheSecretChanges() {
    String hmac = key(4711, "key-1", SECRET);

    assertThat(hmac).matches("[0-9a-f]{64}").isEqualTo(key(4711, "key-1", SECRET));
    assertThat(key(4712, "key-1", SECRET)).isNotEqualTo(hmac);
    assertThat(key(4711, "key-1", "another-slot-secret-of-32-characters!".getBytes(StandardCharsets.UTF_8)))
        .isNotEqualTo(hmac);
  }

  @Test
  void handlesPassThroughUnbound() {
    FakeSandboxService sandboxes = new FakeSandboxService();
    var instance = new InstanceSandboxes(sandboxes, 4711, SECRET);
    String handle = instance.create("key-1").handle();

    assertThat(new InstanceSandboxes(sandboxes, 9999, SECRET).open(handle).handle())
        .as("a handle passed on shares its sandbox on purpose").isEqualTo(handle);
  }
}
