package io.github.kalpak44.workspacedai.api.mail;

import java.util.Arrays;
import java.util.Objects;

/**
 * @param id what the HTML refers to it by, as {@code cid:<id>}
 */
public record MailerInlineImage(String id, String contentType, String filename, byte[] content) {

  // A record compares an array by identity; two images with the same bytes are the same.
  @Override
  public boolean equals(Object other) {
    return other
            instanceof
            MailerInlineImage(var otherId, var otherType, var otherFilename, var otherContent)
        && id.equals(otherId)
        && contentType.equals(otherType)
        && filename.equals(otherFilename)
        && Arrays.equals(content, otherContent);
  }

  @Override
  public int hashCode() {
    return Objects.hash(id, contentType, filename, Arrays.hashCode(content));
  }

  @Override
  public String toString() {
    return "InlineImage[" + id + ", " + contentType + ", " + content.length + " bytes]";
  }
}
