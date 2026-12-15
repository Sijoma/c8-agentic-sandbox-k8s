package io.camunda.connector.sandbox.substrate.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ActorCountsTest {

  private Instant now = Instant.parse("2026-12-14T12:00:00Z");
  private final AtomicInteger lists = new AtomicInteger();

  private final Clock clock = new Clock() {
    @Override public ZoneId getZone() {
      return ZoneId.of("UTC");
    }

    @Override public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override public Instant instant() {
      return now;
    }
  };

  private final ActorApi actors = new ActorApi() {
    @Override public Optional<ActorRecord> get(String name) {
      return Optional.empty();
    }

    @Override public List<ActorRecord> list() {
      lists.incrementAndGet();
      return List.of();
    }

    @Override public ActorRecord create(String name, String template) {
      throw new UnsupportedOperationException();
    }

    @Override public void setWorkerSelector(String name, String uid, Map<String, String> matchLabels) {}

    @Override public void suspend(String name) {}

    @Override public void createEgressPolicy(String name, List<Posture.Rule> rules) {}
  };

  @Test
  void listsAtMostOncePerMaxAge() {
    ActorCounts counts = new ActorCounts(actors, Duration.ofSeconds(5), clock);

    counts.actors();
    now = now.plusSeconds(4);
    counts.actors();
    assertThat(lists).hasValue(1);

    now = now.plusSeconds(2);
    counts.actors();
    assertThat(lists).hasValue(2);
  }
}
