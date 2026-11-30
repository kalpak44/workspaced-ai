package io.github.kalpak44.workspacedai.api.mail;

/** Sends mail; {@link MailjetMailer} sends it through Mailjet's API. */
public interface Mailer {

  /**
   * @return the id the mail service gave the message
   * @throws MailUnavailableException when nothing can be sent right now
   * @throws MailFailedException when the mail service refused the message
   */
  String send(MailerMail mail);
}
