package com.servicerequests.requests.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RequestTimingTest {
  @Test
  void aPendingProposalExpiresAtTheFirstMillisecondOfTheOfferedDeadline() {
    var boundary = Instant.parse("2026-03-01T00:00:00.000Z");
    var proposal =
        new RequestDeadline.Proposal(
            UUID.randomUUID(),
            RequestDeadline.Status.PENDING,
            boundary,
            "График",
            boundary.minusSeconds(1),
            UUID.randomUUID(),
            "Руководитель",
            false);
    for (long offset : new long[] {-1, 0, 1}) {
      var clock = Clock.fixed(boundary.plusMillis(offset), ZoneOffset.UTC);
      var projected = proposal.detail(clock.instant());
      assertThat(projected.status())
          .isEqualTo(offset < 0 ? RequestDeadline.Status.PENDING : RequestDeadline.Status.EXPIRED);
      assertThat(projected.proposedDueAt()).isEqualTo("2026-03-01T00:00:00.000Z");
      assertThat(proposal.status()).isEqualTo(RequestDeadline.Status.PENDING);
    }
  }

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
