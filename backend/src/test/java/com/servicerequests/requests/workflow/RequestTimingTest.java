package com.servicerequests.requests.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RequestTimingTest {
  @Test
  void acceptanceAttentionIncludesTheFirstMillisecondAtTheUtcBoundary() {
    var revision =
        new RequestViews.Revision(UUID.randomUUID(), "Решение", "2026-02-28T23:59:59.999Z");
    var boundary = Instant.parse("2026-03-01T23:59:59.999Z");
    assertThat(revision.attentionAt()).isEqualTo(boundary);
    for (long offset : new long[] {-1, 0, 1}) {
      var clock = Clock.fixed(boundary.plusMillis(offset), ZoneOffset.UTC);
      assertThat(revision.needsAttention(clock.instant())).isEqualTo(offset >= 0);
    }
  }
}
