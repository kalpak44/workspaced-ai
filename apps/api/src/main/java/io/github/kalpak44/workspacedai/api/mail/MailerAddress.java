package io.github.kalpak44.workspacedai.api.mail;

/**
 * @param name shown beside the address; blank shows the address alone
 */
public record MailerAddress(String email, String name) {

  public static MailerAddress of(String email) {
    return new MailerAddress(email, null);
  }
}
