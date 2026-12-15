package io.camunda.connector.sandbox.substrate.adapter;

import io.camunda.connector.sandbox.substrate.adapter.ActorApi.ActorRecord;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * The atespace's actors, listed at most once per {@code maxAge}, for the sandbox limits. One per connectors runtime,
 * shared by its postures. A count can be up to {@code maxAge} old: the limits are soft.
 */
public final class ActorCounts {

  private final ActorApi actors;
  private final Duration maxAge;
  private final Clock clock;
  private List<ActorRecord> cached;
  private Instant listedAt;

  public ActorCounts(ActorApi actors, Duration maxAge, Clock clock) {
    this.actors = Objects.requireNonNull(actors);
    this.maxAge = Objects.requireNonNull(maxAge);
    this.clock = Objects.requireNonNull(clock);
  }

  synchronized List<ActorRecord> actors() {
    Instant now = clock.instant();
    if (cached == null || now.isAfter(listedAt.plus(maxAge))) {
      cached = List.copyOf(actors.list());
      listedAt = now;
    }
    return cached;
  }
}
