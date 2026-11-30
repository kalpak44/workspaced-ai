package io.github.kalpak44.workspacedai.agenthub.agent;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * A token issued for one VM, kept only as its SHA-256 so the table alone cannot enroll anyone.
 *
 * @param hash SHA-256 of the token as the VM presents it
 */
public record EnrollmentToken(UUID vmId, byte[] hash, Instant expiresAt) {
  public EnrollmentToken {
    hash = hash == null ? null : hash.clone();
  }

  @Override
  public byte[] hash() {
    return hash == null ? null : hash.clone();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof EnrollmentToken(var otherVmId, var otherHash, var otherExpiresAt)
        && Objects.equals(vmId, otherVmId)
        && Objects.equals(expiresAt, otherExpiresAt)
        && Arrays.equals(hash, otherHash);
  }

  @Override
  public int hashCode() {
    return Objects.hash(vmId, expiresAt, Arrays.hashCode(hash));
  }

  @Override
  public String toString() {
    return "EnrollmentToken[vmId="
        + vmId
        + ", hash="
        + (hash == null ? 0 : hash.length)
        + " bytes]";
  }
}
