package io.github.kalpak44.workspacedai.api.funnel;

import static io.github.kalpak44.workspacedai.api.funnel.FunnelService.RETENTION;

import io.github.kalpak44.workspacedai.api.auth.UserEntity;
import java.time.Instant;

/** The counts for one group of accounts, added up one account at a time. */
final class FunnelServiceTally {

  long signedUp;

  long demoStarted;

  long paid;

  long retentionEligible;

  long retained;

  void add(UserEntity user, boolean hasPaid, Instant lastCharged, Instant now) {
    signedUp++;
    if (user.getDemoStartedAt() != null) {
      demoStarted++;
    }
    if (hasPaid) {
      paid++;
    }
    var due = user.getCreatedAt().plus(RETENTION);
    if (!due.isAfter(now)) {
      retentionEligible++;
    }
    if (lastCharged != null && !lastCharged.isBefore(due)) {
      retained++;
    }
  }

  Funnel.Counts counts() {
    return new Funnel.Counts(signedUp, demoStarted, paid, retentionEligible, retained);
  }
}
