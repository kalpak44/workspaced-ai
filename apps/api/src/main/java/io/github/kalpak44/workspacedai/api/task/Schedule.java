package io.github.kalpak44.workspacedai.api.task;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.springframework.scheduling.support.CronExpression;

/** A task's cron expression read in its time zone. */
record Schedule(List<CronExpression> crons, ZoneId zone) {

  /** Empty when either is not valid, with no reason; {@link #error} gives one. */
  static Optional<Schedule> of(String cron, String timeZone) {
    if (timeZone == null || error(cron, timeZone) != null) {
      return Optional.empty();
    }
    return Optional.of(new Schedule(expressions(cron), ZoneId.of(timeZone.strip())));
  }

  /** Why the cron expression or the time zone is not valid, or null when both are. */
  static String error(String cron, String timeZone) {
    try {
      expressions(cron);
    } catch (IllegalArgumentException _) {
      return "the cron expression is not valid: use five fields (minute, hour, day of month, month,"
          + " day of week) or a macro such as @daily";
    }
    try {
      ZoneId.of(timeZone == null ? "" : timeZone.strip());
    } catch (DateTimeException _) {
      return "the time zone is not valid: use one such as Europe/Sofia";
    }
    return null;
  }

  /** Whether the expression matches the minute that starts at {@code minute}. */
  boolean matches(Instant minute) {
    var at = minute.atZone(zone);
    var local = at.toLocalDateTime();
    // Use the first occurrence of a repeated wall-clock minute, even after reconnects.
    if (!at.getOffset().equals(zone.getRules().getValidOffsets(local).getFirst())) return false;
    return crons.stream().anyMatch(cron -> local.equals(cron.next(local.minusSeconds(1))));
  }

  /** The next real minute, strictly after the instant, skipping gaps and second occurrences. */
  Optional<Instant> next(Instant after) {
    return crons.stream()
        .map(cron -> next(cron, after))
        .flatMap(Optional::stream)
        .min(Instant::compareTo);
  }

  private Optional<Instant> next(CronExpression cron, Instant after) {
    LocalDateTime local = after.atZone(zone).toLocalDateTime();
    while ((local = cron.next(local)) != null) {
      var offsets = zone.getRules().getValidOffsets(local);
      if (offsets.isEmpty()) continue;
      var candidate = local.toInstant(offsets.getFirst());
      if (candidate.isAfter(after)) return Optional.of(candidate);
    }
    return Optional.empty();
  }

  /** Vixie cron ORs restricted day fields; a leading wildcard keeps intersection semantics. */
  private static List<CronExpression> expressions(String cron) {
    var text = cron == null ? "" : cron.strip();
    if (text.startsWith("@")) {
      return List.of(CronExpression.parse(text.toLowerCase(Locale.ROOT)));
    }
    var fields = text.toUpperCase(Locale.ROOT).split("\\s+");
    if (fields.length != 5) throw new IllegalArgumentException("not five fields");
    var dayWildcard = fields[2].startsWith("*");
    var weekWildcard = fields[4].startsWith("*");
    // Spring starts a weekday wildcard at Monday; Vixie starts it at Sunday (zero).
    fields[4] = fields[4].replace("*/", "0-6/");
    var parsed = CronExpression.parse("0 " + String.join(" ", fields));
    if (dayWildcard || weekWildcard) return List.of(parsed);
    var alternatives = new ArrayList<CronExpression>();
    var dom = fields[2];
    fields[2] = "*";
    alternatives.add(CronExpression.parse("0 " + String.join(" ", fields)));
    fields[2] = dom;
    fields[4] = "*";
    alternatives.add(CronExpression.parse("0 " + String.join(" ", fields)));
    return List.copyOf(alternatives);
  }
}
