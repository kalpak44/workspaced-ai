package io.github.kalpak44.workspacedai.vmmanager.vm;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@Entity
@Table(name = "vm_desired_state")
class DesiredStateEntity {
  @Id
  @Column(name = "vm_id", nullable = false)
  private UUID vmId;

  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "document", nullable = false, columnDefinition = "jsonb")
  private DesiredState document;

  @Column(name = "negotiated", nullable = false)
  private boolean negotiated;

  @Column(name = "observed_revision", nullable = false)
  private long observedRevision;

  @Column(name = "applied_revision", nullable = false)
  private long appliedRevision;

  @Column(name = "pushed_at")
  private Instant pushedAt;

  @Column(name = "last_sent_at")
  private Instant lastSentAt;

  @Column(name = "behind_since")
  private Instant behindSince;

  protected DesiredStateEntity() { // For JPA.
  }

  DesiredStateEntity(UUID vmId, DesiredState document) {
    this.vmId = vmId;
    this.document = document;
  }

  DesiredState document() {
    return document;
  }

  boolean negotiated() {
    return negotiated;
  }

  boolean pending() {
    return observedRevision < document.revision();
  }

  void replace(DesiredState next) {
    document = next;
    pushedAt = null;
    lastSentAt = null;
    behindSince = null;
  }

  void negotiate(boolean selected) {
    negotiated = selected;
  }

  void observe(long revision, Instant now) {
    // A boot may have lost its state; the current connection's observation is authoritative.
    if (revision > document.revision())
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown state revision");
    observedRevision = revision;
    if (!pending()) behindSince = null;
    else if (behindSince == null) behindSince = now;
  }

  boolean resendDue(Instant now) {
    return pending()
        && behindSince != null
        && behindSince.plusSeconds(60).isBefore(now)
        && (lastSentAt == null || lastSentAt.plusSeconds(60).isBefore(now));
  }

  void pushed(Instant now) {
    if (pushedAt == null) pushedAt = now;
    lastSentAt = now;
    if (behindSince == null) behindSince = now;
  }

  Duration applied(long revision, boolean success, Instant now) {
    if (revision > document.revision())
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown state revision");
    if (!success || revision != document.revision()) return null;
    observedRevision = revision;
    behindSince = null;
    if (revision <= appliedRevision) return null;
    appliedRevision = revision;
    return pushedAt == null ? null : Duration.between(pushedAt, now).abs();
  }
}
